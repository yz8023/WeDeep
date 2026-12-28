package com.zeroui.template.wechat

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** What an archive holds, read before anything is restored. */
data class ArchivePreview(
    val scope: String,
    val createdText: String,
    val files: Int,
    val bytes: Long,
    val hasPlain: Boolean,
    val hasRaw: Boolean,
)

/**
 * Restores a ZIP written by [AccountArchive] as a new, separate account.
 * Existing accounts are never overwritten or modified. Restoring copies files only;
 * a raw database without a key still needs decryption before it can be read.
 */
class AccountRestore(private val context: Context, private val ws: Workspace) {
    private val cr = context.contentResolver

    /** Streams through the archive and validates every entry without extracting anything. */
    fun preview(uri: Uri): ArchivePreview {
        var scope: String? = null
        var created: String? = null
        var files = 0
        var bytes = 0L
        var hasPlain = false
        var hasRaw = false
        val input = requireNotNull(cr.openInputStream(uri)) { "archive unavailable" }
        input.use {
            ZipInputStream(BufferedInputStream(it)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == MarkerName) {
                        val text = zip.readBytes().toString(Charsets.UTF_8)
                        scope = text.lineSequence().firstOrNull { it.startsWith("scope=") }?.removePrefix("scope=")
                        created = text.lineSequence().firstOrNull { it.startsWith("createdAt=") }?.removePrefix("createdAt=")?.toLongOrNull()?.let { ms ->
                            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(java.util.Date(ms))
                        }
                    } else {
                        val target = entryTarget(entry.name) ?: throw IllegalArgumentException("unsupported entry")
                        if (entry.name == "database/plain.db") hasPlain = true
                        if (target.startsWith("raw/")) hasRaw = true
                        files++
                        bytes += drain(zip)
                    }
                    zip.closeEntry()
                }
            }
        }
        require(scope != null) { "not a WeDeep archive" }
        require(files > 0) { "archive is empty" }
        val label = ArchiveScope.entries.firstOrNull { it.name == scope }?.label ?: "未知"
        return ArchivePreview(label, created ?: "未知", files, bytes, hasPlain, hasRaw)
    }

    /** Extracts into a staging folder, then publishes it as a new account. Returns the new account id. */
    fun restore(uri: Uri, cancelled: () -> Boolean): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        val id = "restore_$token"
        val stage = File(ws.root, "_restore-$token").apply { check(mkdirs()) }
        try {
            val archive = File(stage, "archive.zip")
            val input = requireNotNull(cr.openInputStream(uri)) { "archive unavailable" }
            input.use { src -> archive.outputStream().use { out -> src.copyTo(out, 64 * 1024) } }
            val account = File(stage, id)
            ZipFile(archive).use { zip ->
                requireNotNull(zip.getEntry(MarkerName)) { "not a WeDeep archive" }
                val plan = zip.entries().toList().filter { it.name != MarkerName }.map { entry ->
                    entry to (entryTarget(entry.name) ?: throw IllegalArgumentException("unsupported entry"))
                }
                require(plan.isNotEmpty()) { "archive is empty" }
                for ((entry, rel) in plan) {
                    if (cancelled()) throw CancellationException("cancelled")
                    val target = File(account, rel).apply { parentFile?.mkdirs() }
                    zip.getInputStream(entry).use { i -> target.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
                }
            }
            archive.delete()
            File(account, "meta.json").writeText(
                kotlinx.serialization.json.Json.encodeToString(AccountMeta.serializer(), AccountMeta(id, source = Source.Import.name)),
            )
            val destination = ws.dir(id)
            check(!destination.exists() && account.renameTo(destination)) { "restore promotion failed" }
            return id
        } finally {
            stage.deleteRecursively()
        }
    }

    private companion object {
        const val MarkerName = "ARCHIVE.txt"
    }
}

/** Reads [input] to the end without keeping the data; returns the number of bytes read. */
private fun drain(input: java.io.InputStream): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return total
        total += n
    }
}

/**
 * Maps an archive entry to a path inside the account folder, or null when the entry is not
 * part of a WeDeep archive. Rejects absolute paths, parent references and unknown folders.
 */
internal fun entryTarget(name: String): String? {
    if (name == "database/plain.db") return "plain.db"
    if (name.startsWith("database/raw/")) {
        val leaf = name.removePrefix("database/raw/")
        return if (isSafeLeaf(leaf) && (leaf.endsWith(".db") || leaf.contains(".db-"))) "raw/$leaf" else null
    }
    if (name.startsWith("resources/")) {
        val rel = name.removePrefix("resources/")
        return if (isSafeRelative(rel)) "media/$rel" else null
    }
    return null
}

private fun isSafeLeaf(name: String) = name.isNotEmpty() && !name.contains('/') && isSafeRelative(name)

private fun isSafeRelative(path: String): Boolean =
    path.isNotEmpty() && !path.startsWith("/") && !path.contains(':') && !path.contains('\\') &&
        path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
