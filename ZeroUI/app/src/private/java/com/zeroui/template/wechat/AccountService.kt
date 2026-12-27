package com.zeroui.template.wechat

import android.database.sqlite.SQLiteDatabase
import app.wedeep.core.crypto.CredentialDiscovery
import app.wedeep.core.crypto.CipherValidationException
import app.wedeep.core.crypto.DatabaseCipher
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** All key discovery/decryption uses the account's snapshot, never live WeChat files. */
class AccountService(private val ws: Workspace) {
    private class StageFailure(val reason: Reason) : Exception(reason.name)
    private fun fingerprint(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { source ->
            val buffer = ByteArray(1024 * 1024)
            while (true) { val n = source.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    private fun rawFingerprint(hash: String): String = listOf(ws.rawDb(hash), ws.rawWal(hash))
        .filter { it.isFile }.joinToString(":") { fingerprint(it) }

    fun isFresh(hash: String): Boolean = runCatching {
        val meta = ws.readMeta(hash) ?: return false
        meta.decryptedAt > 0 && meta.lastError.isEmpty() && ws.plain(hash).isFile &&
            ws.rawDb(hash).isFile && meta.rawSha256 == rawFingerprint(hash)
    }.getOrDefault(false)

    fun isLoggedInAccount(hash: String): Boolean = runCatching {
        CredentialDiscovery.discover(ws.prefsDir(hash), ws.keyInfo(hash), ws.readMeta(hash)?.accountHash?.ifBlank { hash } ?: hash)
            .uins.any { it.accountMatched }
    }.getOrDefault(false)

    /** Snapshots are retained. Clearing derived caches must not delete recovery material. */
    fun dropRaw(hash: String) = Unit

    suspend fun prepare(hash: String, force: Boolean = false, manualUin: String? = null,
                        manualImei: String? = null, cancelled: () -> Boolean = { false },
                        onProgress: (PrepareProgress) -> Unit = {}): PrepareResult = withContext(Dispatchers.IO) {
        var meta = ws.readMeta(hash) ?: AccountMeta(hash)
        fun failed(reason: Reason): PrepareResult.Failed {
            meta = meta.copy(lastError = reason.name)
            ws.writeMeta(meta)
            return PrepareResult.Failed(reason, meta)
        }
        val raw = ws.rawDb(hash)
        if (!raw.isFile) return@withContext failed(Reason.NoDatabase)
        if (raw.length() < 1024) return@withContext failed(Reason.TooSmall)
        if (cancelled()) return@withContext failed(Reason.Cancelled)
        if (!force && manualUin == null && manualImei == null && isFresh(hash)) return@withContext PrepareResult.Ready(meta, true)
        val temp = File(ws.dir(hash), "plain.db.pending")
        try {
            temp.delete()
            onProgress(PrepareProgress(PrepareProgress.Phase.Probing))
            val accountHash = meta.accountHash.ifBlank { hash }
            val inputs = CredentialDiscovery.discover(ws.prefsDir(hash), ws.keyInfo(hash), accountHash,
                manualUin?.takeIf { it.isNotBlank() } ?: meta.manualUin.takeIf { it.isNotEmpty() } ?: meta.uin.takeIf { meta.decryptedAt>0 && it.isNotEmpty() },
                manualImei?.takeIf { it.isNotBlank() } ?: meta.manualImei.takeIf { it.isNotEmpty() } ?: meta.imei.takeIf { meta.decryptedAt>0 && it.isNotEmpty() })
            if (inputs.uins.isEmpty()) return@withContext failed(Reason.NoUin)
            if (accountHash.matches(Regex("[0-9a-f]{32}")) && inputs.uins.none { it.accountMatched })
                return@withContext failed(Reason.AccountMismatch)
            val before = rawFingerprint(hash)
            val credential = DatabaseCipher.probe(raw, inputs, accountHash, cancelled)
            val result = DatabaseCipher.decrypt(raw, ws.rawWal(hash), temp, credential, cancelled) { done, total ->
                onProgress(PrepareProgress(PrepareProgress.Phase.Decrypting, done, total))
            }
            if (cancelled()) throw CancellationException("cancelled")
            onProgress(PrepareProgress(PrepareProgress.Phase.Indexing))
            var messages = 0L; var nickname = ""; var selfUser = ""
            SQLiteDatabase.openDatabase(temp.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("PRAGMA integrity_check", null).use { c ->
                    if (!c.moveToFirst() || c.getString(0) != "ok" || c.moveToNext()) throw StageFailure(Reason.IntegrityFailed)
                }
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('message','rcontact')", null).use { c ->
                    if (c.count != 2) throw StageFailure(Reason.IntegrityFailed)
                }
                db.rawQuery("SELECT count(*) FROM message", null).use { c -> if (c.moveToFirst()) messages = c.getLong(0) }
                fun info(id: Int): String = runCatching {
                    db.rawQuery("SELECT value FROM userinfo WHERE id=?", arrayOf(id.toString())).use { c -> if (c.moveToFirst()) c.getString(0).orEmpty() else "" }
                }.getOrDefault("")
                nickname = info(4); selfUser = info(2)
                if(selfUser.isBlank()) {
                    // A profile belongs to this verified snapshot, never the last global account.
                    val profile=listOf(ws.profilePrefs(hash),File(ws.prefsDir(hash),"com.tencent.mm_preferences.xml")).firstOrNull {it.isFile && it.length()<=2*1024*1024}
                    val username=profile?.let { file -> runCatching {
                        val xml=file.readText();require(!xml.contains("<!DOCTYPE",true) && !xml.contains("<!ENTITY",true))
                        val parser=javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {isExpandEntityReferences=false}
                        val doc=parser.newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.StringReader(xml)))
                        val nodes=doc.documentElement.childNodes
                        (0 until nodes.length).map {nodes.item(it)}.firstOrNull {it.attributes?.getNamedItem("name")?.nodeValue=="login_weixin_username"}?.textContent.orEmpty()
                    }.getOrDefault("") }.orEmpty()
                    if(username.isNotBlank()) db.rawQuery("SELECT nickname FROM rcontact WHERE username=?",arrayOf(username)).use {c ->
                        if(c.moveToFirst()) { selfUser=username; if(nickname.isBlank()) nickname=c.getString(0).orEmpty() }
                    }
                }
            }
            if (cancelled()) throw CancellationException("cancelled")
            if (before != rawFingerprint(hash)) throw StageFailure(Reason.SnapshotChanged)
            // The existing active plain copy is preserved until candidate validation completed.
            val plain = ws.plain(hash)
            val previous = File(ws.dir(hash), "plain.db.previous")
            previous.delete()
            if (plain.isFile && !plain.renameTo(previous)) error("Previous copy preservation failed")
            if (!temp.renameTo(plain)) {
                if (previous.isFile) previous.renameTo(plain)
                error("Validated copy promotion failed")
            }
            val salt = raw.inputStream().use { val bytes = ByteArray(16); check(it.read(bytes) == 16); bytes.joinToString("") { b -> "%02x".format(b) } }
            meta = meta.copy(accountHash = accountHash, uin = credential.uin, imei = credential.device,
                profile = credential.profile.name.lowercase(), pageSize = credential.pageSize, rawStamp = raw.lastModified(),
                rawSha256 = before, decryptedAt = System.currentTimeMillis(), messageCount = messages,
                walPages = result.wal.appliedPages, lastTried = credential.attempts, lastError = "",
                nickname = nickname, selfUser = selfUser, salt = salt,
                manualUin = manualUin ?: meta.manualUin, manualImei = manualImei ?: meta.manualImei)
            ws.writeMeta(meta)
            PrepareResult.Ready(meta, false)
        } catch (_: CancellationException) {
            failed(Reason.Cancelled)
        } catch (e: StageFailure) {
            failed(e.reason)
        } catch (_: CipherValidationException) {
            failed(Reason.NoMatch)
        } catch (_: Exception) {
            failed(Reason.Error)
        } finally { temp.delete() }
    }

    /** No credentials, hashes identifying an account, or chat contents in diagnostic text. */
    fun report(hash: String): String {
        val meta = ws.readMeta(hash)
        return "profile=${meta?.profile.orEmpty()}\npageSize=${meta?.pageSize ?: 0}\n" +
            "messages=${meta?.messageCount ?: 0}\nerror=${meta?.lastError.orEmpty()}\nwriteback=${if (meta?.source == Source.Root.name) "root" else "offline"}\n"
    }
}
