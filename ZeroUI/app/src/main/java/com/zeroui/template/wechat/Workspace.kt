package com.zeroui.template.wechat

import android.content.Context
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Where a snapshot came from. */
enum class Source { Root, Import }

/** Persistent facts about one account snapshot. */
@Serializable
data class AccountMeta(
    val hash: String,
    val source: String = Source.Import.name,
    val uin: String = "",
    val imei: String = "",
    val profile: String = "",
    val pageSize: Int = 0,
    val rawStamp: Long = 0,
    val decryptedAt: Long = 0,
    val messageCount: Long = 0,
    val walPages: Int = 0,
    val manualUin: String = "",
    val manualImei: String = "",
    val lastTried: Int = 0,
    val lastError: String = "",
    val nickname: String = "",
    /** Hex of the 16 byte salt of the encrypted database; lets a re-encrypt run without the raw file. */
    val salt: String = "",
    val selfUser: String = "",
    val accountHash: String = "",
    val androidUserId: Int = 0,
    val packageName: String = "com.tencent.mm",
    val sourceRoot: String = "",
    val rawSha256: String = "",
)

private val MetaJson = Json { ignoreUnknownKeys = true; prettyPrint = true }

/** Private storage layout: `wx/<hash>/{raw,media,cache,plain.db,meta.json}`. */
class Workspace(context: Context, baseDirectory: File? = null) {
    val base = baseDirectory ?: com.zeroui.template.BuildConfig.WORKSPACE_ROOT.takeIf { it.isNotEmpty() }?.let(::File) ?: context.applicationContext.filesDir
    val root = File(base, "wx").apply { mkdirs() }
    val backupRoot = File(base, "wx-backups").apply { mkdirs() }

    fun dir(hash: String): File {
        require(hash.matches(Regex("[A-Za-z0-9_.-]{1,160}")) && hash != "." && hash != "..") { "Invalid account identity" }
        return File(root, hash)
    }
    fun raw(hash: String) = File(dir(hash), "raw").apply { mkdirs() }
    fun media(hash: String) = File(dir(hash), "media")
    fun cache(hash: String) = File(dir(hash), "cache")
    fun plain(hash: String) = File(dir(hash), "plain.db")
    fun rawDb(hash: String) = File(raw(hash), "EnMicroMsg.db")
    fun rawWal(hash: String) = File(raw(hash), "EnMicroMsg.db-wal")
    fun prefsDir(hash: String) = File(raw(hash), "prefs")
    fun keyInfo(hash: String) = File(raw(hash), "KeyInfo.bin")
    fun profilePrefs(hash: String) = File(raw(hash), "profile.xml")
    private fun metaFile(hash: String) = File(dir(hash), "meta.json")

    fun accounts(): List<String> =
        root.listFiles { f -> f.isDirectory && !f.name.startsWith("_") }?.map { it.name }?.sorted().orEmpty()

    /** Diagnostics retain their own namespaces but never appear as user accounts. */
    fun visibleAccounts(): List<String> = accounts().filter { id ->
        val meta=readMeta(id) ?: return@filter false
        val diagnostic=listOf("edit_","artifact_","saf_","voice_","import_image_fixture","import_chat_fixture").any(id::startsWith)
        !diagnostic && (plain(id).isFile || rawDb(id).isFile || meta.source==Source.Root.name &&
            id.matches(Regex("u[0-9]+_com\\.tencent\\.mm_[0-9a-f]{32}")))
    }

    /** Fail at the directory boundary, not later as an ambiguous missing media file. */
    fun writableDirectory(directory: File): File {
        check(directory.isDirectory || directory.mkdirs()) { "Workspace directory creation failed" }
        check(directory.canWrite()) { "Workspace directory is read-only" }
        return directory
    }

    fun readMeta(hash: String): AccountMeta? = runCatching {
        MetaJson.decodeFromString<AccountMeta>(metaFile(hash).readText())
    }.getOrNull()

    fun writeMeta(meta: AccountMeta) {
        dir(meta.hash).mkdirs()
        metaFile(meta.hash).writeText(MetaJson.encodeToString(AccountMeta.serializer(), meta))
    }

    /** Removes decrypted data and caches, keeping the raw snapshot. */
    fun clearDerived(hash: String) {
        plain(hash).delete()
        File(dir(hash), "plain.db.tmp").delete()
        cache(hash).deleteRecursively()
        readMeta(hash)?.let { writeMeta(it.copy(decryptedAt = 0, messageCount = 0)) }
    }

    fun deleteAccount(hash: String) {
        dir(hash).deleteRecursively()
    }

    fun sizeOf(hash: String): Long = dir(hash).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Staging area for files that belong to every account of an import. */
    fun staging(): File = File(root, "_staging").apply { deleteRecursively(); mkdirs() }
}
