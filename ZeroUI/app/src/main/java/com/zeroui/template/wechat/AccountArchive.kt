package com.zeroui.template.wechat

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.BufferedOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What a ZIP archive contains. Each option is independent. */
enum class ArchiveScope(val label: String, val database: Boolean, val resources: Boolean) {
    Database("仅数据库", true, false),
    Resources("仅资源文件", false, true),
    Both("数据库和资源文件", true, true),
}

/**
 * Packs one account's local data into a ZIP written through the Storage Access Framework.
 *
 * Never archived: login credentials (KeyInfo.bin, shared_prefs), meta.json (contains IMEI),
 * and the cache directory. The archive is a file-level copy for personal backup, not a restorable login image.
 */
class AccountArchive(private val context: Context, private val ws: Workspace) {
    private val cr = context.contentResolver

    /** Returns the created document; on failure or cancellation the partial file is deleted. */
    fun archive(
        hash: String,
        treeUri: Uri,
        scope: ArchiveScope,
        cancelled: () -> Boolean,
        onProgress: (done: Int, total: Int) -> Unit,
    ): Uri {
        val files = collect(hash, scope)
        check(files.isNotEmpty()) { "没有可归档的文件" }
        val treeRoot = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val name = "WeDeep-archive-${hash.replace(Regex("[^A-Za-z0-9._-]"), "_")}-${scope.name.lowercase(Locale.US)}-$stamp.zip"
        val doc = DocumentsContract.createDocument(cr, treeRoot, "application/zip", name) ?: error("cannot create $name")
        try {
            cr.openOutputStream(doc)!!.use { out ->
                ZipOutputStream(BufferedOutputStream(out)).use { zip ->
                    val index = StringBuilder()
                    files.forEachIndexed { i, (entry, file) ->
                        if (cancelled()) throw CancellationException("cancelled")
                        zip.putNextEntry(ZipEntry(entry))
                        file.inputStream().use { it.copyTo(zip, 64 * 1024) }
                        zip.closeEntry()
                        index.append(entry).append('\t').append(file.length()).append('\n')
                        onProgress(i + 1, files.size)
                    }
                    zip.putNextEntry(ZipEntry("ARCHIVE.txt"))
                    zip.write("scope=${scope.name}\ncreatedAt=${System.currentTimeMillis()}\nfiles:\n$index".toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        } catch (e: Throwable) {
            runCatching { DocumentsContract.deleteDocument(cr, doc) }
            throw e
        }
        return doc
    }

    /** (entry name inside the ZIP, source file). Exposed for tests and the summary count. */
    fun collect(hash: String, scope: ArchiveScope): List<Pair<String, File>> {
        val out = mutableListOf<Pair<String, File>>()
        if (scope.database) {
            ws.raw(hash).listFiles().orEmpty()
                .filter { it.isFile && (it.name.endsWith(".db") || it.name.contains(".db-")) }
                .sortedBy { it.name }
                .forEach { out += "database/raw/${it.name}" to it }
            ws.plain(hash).takeIf { it.isFile }?.let { out += "database/plain.db" to it }
        }
        if (scope.resources) {
            val media = ws.media(hash)
            if (media.isDirectory) {
                media.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { f ->
                    out += "resources/" + f.relativeTo(media).invariantSeparatorsPath to f
                }
            }
        }
        return out
    }
}
