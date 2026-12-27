package com.zeroui.template.diagnostics

import android.content.Context
import android.content.ContextWrapper
import com.zeroui.template.wechat.*
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking

/** Run with app_process against explicit copied fixtures, no live WeChat path access. */
object OfflinePrepareMain {
    private fun hash(f: File): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
        }
        return md.digest()
    }
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        require(args.size in 1..2)
        val project = File(args[0]).canonicalFile
        val fixture = File(project, "work/restore-checks/initial-user-0")
        require(fixture.isDirectory)
        val data = File(project, "work/android-runtime-check").apply { mkdirs() }
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = data
            override fun getApplicationContext(): Context = this
        }
        val ws = Workspace(context, data)
        val service = AccountService(ws)
        if (args.getOrNull(1) == "--export-verified") {
            val account = ws.accounts().single { ws.readMeta(it)?.decryptedAt?.let { t -> t > 0 } == true }
            val meta = ws.readMeta(account)!!
            val records = ChatDb(ws.plain(account)).use { db ->
                db.contacts(meta.selfUser).map { app.wedeep.core.contacts.ContactRecord(it.username,it.nickname,it.remark,it.alias,it.isGroup) }
            }
            val out = File(project, "work/export-real").apply { mkdirs() }
            for (groups in listOf(false,true)) for (format in app.wedeep.core.contacts.ContactFormat.entries) {
                val rows = records.filter { it.isGroup == groups }
                val file = File(out, "${if(groups) "groups" else "contacts"}.${format.extension}")
                val options = app.wedeep.core.contacts.ContactExportOptions(app.wedeep.core.contacts.ContactField.entries,true)
                file.outputStream().use { app.wedeep.core.contacts.ContactExport.write(rows,format,options,it) }
            }
            val report = "{\"contact_count\":${records.count { !it.isGroup }},\"group_count\":${records.count { it.isGroup }},\"formats_generated\":4,\"raw_values\":true,\"inferred_fields\":false}"
            File(out,"summary.json").writeText(report)
            println(report)
            return@runBlocking
        }
        if (args.getOrNull(1) == "--snapshot-fixture") {
            val fixtureRoot = object : RootChannel() {
                override fun identity(id: String): RootAccount {
                    val real = super.identity(id)
                    return real.copy(rootPath = fixture.path)
                }
                override fun exec(script: String): Pair<Int, String> {
                    if (script.startsWith("am force-stop") || script.startsWith("ps -A")) return 0 to ""
                    return super.exec(script)
                }
            }
            val original = File(fixture, "MicroMsg").listFiles().orEmpty().first { dir ->
                app.wedeep.core.crypto.CredentialDiscovery.discover(File(fixture,"shared_prefs"),File(fixture,"files/KeyInfo.bin"),dir.name).uins.any { it.accountMatched }
            }
            val id = "u0_com.tencent.mm_${original.name}"
            fixtureRoot.pullCredentials(id, ws)
            val capture = SnapshotBackup(fixtureRoot, ws)
            check(capture.capture(id)) { "FIXTURE_SNAPSHOT:${capture.lastFailure}" }
            val ready = service.prepare(id, force = true)
            check(ready is PrepareResult.Ready)
            val fingerprint = hash(ws.rawDb(id))
            check(!SnapshotBackup(fixtureRoot, ws).capture(id, cancelled = { true }))
            check(fingerprint.contentEquals(hash(ws.rawDb(id))))
            val report = "{\"fixture_snapshot_restore_decrypt\":\"passed\",\"cancellation_preserves_previous\":true,\"live_database_written\":false}"
            println(report)
            return@runBlocking
        }
        if (args.getOrNull(1) == "--capture-root") {
            val root = RootChannel()
            check(root.isAvailable())
            val instances = root.discoverInstances()
            val accounts = root.discoverAccounts()
            val selected = accounts.single { account ->
                account.androidUserId == 0 && app.wedeep.core.crypto.CredentialDiscovery.discover(
                    File(fixture, "shared_prefs"), File(fixture, "files/KeyInfo.bin"), account.accountHash).uins.any { it.accountMatched }
            }
            check(root.pullDatabase(selected.id, ws)) { "Consistent root snapshot failed" }
            val result = service.prepare(selected.id, force = true)
            check(result is PrepareResult.Ready) { "Snapshot decryption failed" }
            ChatDb(ws.plain(selected.id)).use { db -> check(db.sessions().isNotEmpty()) }
            val ready = ws.readMeta(selected.id)!!
            check(ready.androidUserId == 0 && ready.accountHash == selected.accountHash)
            println("{\"android_root_snapshot\":\"passed\",\"instances\":${instances.size},\"discovered_accounts\":${accounts.size},\"backup_retained\":true,\"isolated_restore_and_decrypt\":true,\"live_database_written\":false}")
            return@runBlocking
        }
        var readyCount = 0; var unmatchedCount = 0
        for (dir in File(fixture, "MicroMsg").listFiles().orEmpty().filter { File(it, "EnMicroMsg.db").isFile }) {
            val id = "u0_com.tencent.mm_${dir.name}"
            ws.raw(id).mkdirs()
            File(dir, "EnMicroMsg.db").copyTo(ws.rawDb(id), overwrite = true)
            File(dir, "EnMicroMsg.db-wal").takeIf { it.isFile }?.copyTo(ws.rawWal(id), overwrite = true)
            File(fixture, "shared_prefs").copyRecursively(ws.prefsDir(id), overwrite = true)
            File(fixture, "files/KeyInfo.bin").copyTo(ws.keyInfo(id), overwrite = true)
            ws.writeMeta(AccountMeta(id, accountHash = dir.name))
            val before = hash(ws.rawDb(id))
            val result = service.prepare(id, force = true)
            check(hash(ws.rawDb(id)).contentEquals(before)) { "Input mutated" }
            if (result is PrepareResult.Ready) {
                check(result.meta.messageCount > 0)
                check(service.isFresh(id))
                val reused = service.prepare(id)
                check(reused is PrepareResult.Ready && reused.reused)
                val cancelled = service.prepare(id, force = true, cancelled = { true })
                check(cancelled is PrepareResult.Failed && cancelled.reason == Reason.Cancelled)
                check(ws.plain(id).isFile)
                check(!service.report(id).contains(result.meta.uin))
                ChatDb(ws.plain(id)).use { db -> check(db.sessions().isNotEmpty()) }
                readyCount++
            } else {
                check(result is PrepareResult.Failed && result.reason == Reason.AccountMismatch)
                check(!ws.plain(id).exists())
                unmatchedCount++
            }
        }
        check(readyCount == 1 && unmatchedCount == 1)
        println("{\"android_account_service\":\"passed\",\"ready_accounts\":$readyCount,\"isolated_unmatched_accounts\":$unmatchedCount,\"cache_reuse\":true,\"cancellation\":true,\"raw_unchanged\":true,\"live_database_written\":false}")
    }
}
