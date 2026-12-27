package com.zeroui.template.wechat

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable data class BackupEntry(val relativePath: String, val bytes: Long, val sha256: String, val metadata: String)
@Serializable data class BackupManifest(val version: Int = 1, val accountId: String, val androidUserId: Int,
    val packageName: String, val accountHash: String, val sourceRoot: String, val createdAt: Long,
    val entries: List<BackupEntry>, val complete: Boolean = true)

/** A failed capture never replaces the active raw snapshot. Original files are not edited. */
class SnapshotBackup(private val root: RootChannel, private val ws: Workspace) {
    var lastFailure: String = ""
        private set
    private var cancelled: () -> Boolean = { false }
    private fun checkCancelled() { if (cancelled()) throw java.util.concurrent.CancellationException("cancelled") }
    private fun q(v: String) = "'" + v.replace("'", "'\\''") + "'"
    private fun sha(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { src ->
            val buffer = ByteArray(1024 * 1024)
            while (true) { checkCancelled(); val n = src.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    private fun remoteHash(path: String): String {
        val (code, out) = root.exec("sha256sum ${q(path)}")
        check(code == 0) { "Source hash failed" }
        return out.trim().substringBefore(' ').also { check(it.matches(Regex("[0-9a-f]{64}"))) }
    }
    fun capture(id: String, cancelled: () -> Boolean = { false }, onProgress: (String, Int, Int) -> Unit = { _, _, _ -> }): Boolean {
        lastFailure = ""
        this.cancelled = cancelled
        var stateFile: File? = null
        return runCatching {
        ws.writableDirectory(ws.dir(id))
        val account = root.identity(id)
        val time = System.currentTimeMillis()
        val backup = File(ws.backupRoot, "$id/$time-${UUID.randomUUID()}").apply { mkdirs() }
        val files = File(backup, "files").apply { mkdirs() }
        stateFile = File(backup, "STATE")
        fun phase(value: String) {
            checkCancelled()
            stateFile!!.writeText(value + "\n")
            onProgress(value, 0, 0)
        }
        phase("STOPPING_INSTANCE")
        check(root.exec("am force-stop --user ${account.androidUserId} ${account.packageName}").first == 0) { "Stop failed" }
        // Linux UID is account owner; reject remaining processes in exactly that user's package.
        val uid = root.exec("stat -c %u ${q(account.rootPath)}").let { check(it.first == 0); it.second.trim().toInt() }
        val processCheck = root.exec("ps -A -o UID,NAME | awk -v u=$uid '\$1==u && index(\$2,\"com.tencent.mm\")==1 {found=1} END {exit found}'")
        check(processCheck.first == 0) { "WeChat still running" }
        val base = root.accountDir(id)
        val (code, list) = root.exec("find ${q(base)} -maxdepth 1 -type f \\( -name '*.db' -o -name '*.db-*' -o -name '*.db.*' \\) | sort")
        check(code == 0)
        val dbPaths = list.lines().filter { it.startsWith("$base/") }
        check("$base/EnMicroMsg.db" in dbPaths) { "No database" }
        val credentialRelative = listOf("files/KeyInfo.bin", "MicroMsg/systemInfo.cfg", "MicroMsg/CompatibleInfo.cfg") +
            listOf("system_config_prefs.xml", "auth_info_key_prefs.xml", "auth_hold_prefs.xml", "com.tencent.mm_preferences.xml",
                "switch_account_preferences.xml", "com.tencent.mm_preferences_account_history.xml", "com.tencent.mm_preferences_account_switch.xml").map { "shared_prefs/$it" }
        val credentialPaths = credentialRelative.map { "${account.rootPath}/$it" }.filter { root.exec("test -f ${q(it)}").first == 0 }
        val paths = (dbPaths + credentialPaths).distinct()
        phase("COPYING")
        val relativePaths = paths.map { path ->
            path.removePrefix("${account.rootPath}/").also { relative ->
                require(relative != path && relative.split('/').none { it == ".." } && !relative.contains('\n') && !relative.contains('\t'))
            }
        }
        val sizeResult = root.exec("for p in " + paths.joinToString(" ", transform = ::q) + "; do stat -c %s \"\$p\" || exit 1; done")
        check(sizeResult.first == 0)
        val sizes = sizeResult.second.lines().filter(String::isNotBlank).map(String::toLong)
        check(sizes.size == paths.size && backup.usableSpace > sizes.sum() * 3 + 64L * 1024 * 1024) { "Insufficient space" }
        // One root process handles the copy batch; avoids hundreds of su/nsenter startups.
        val script = buildString {
            append("set -eu\nSRC=${q(account.rootPath)}\nDST=${q(files.path)}\n")
            append("for rel in " + relativePaths.joinToString(" ", transform = ::q) + "; do\n")
            append("f=\"\$SRC/\$rel\"; d=\"\$DST/\$rel\"\n")
            append("before=\$(sha256sum \"\$f\" | cut -d' ' -f1)\n")
            append("metadata=\$(stat -c '%s:%u:%g:%a:%Y' \"\$f\")\n")
            append("context=\$(ls -Zd \"\$f\" | cut -d' ' -f1)\n")
            append("mkdir -p \"\$(dirname \"\$d\")\"; cp \"\$f\" \"\$d\"\n")
            append("copied=\$(sha256sum \"\$d\" | cut -d' ' -f1); after=\$(sha256sum \"\$f\" | cut -d' ' -f1)\n")
            append("[ \"\$before\" = \"\$copied\" ] && [ \"\$before\" = \"\$after\" ] || exit 8\n")
            append("printf '%s\\t%s\\t%s\\t%s\\n' \"\$rel\" \"\$before\" \"\$metadata\" \"\$context\"\n")
            append("done\nchown -R ${android.os.Process.myUid()}:${android.os.Process.myUid()} ${q(files.path)}\n")
        }
        File(backup, "CAPTURE_STARTED").writeText(time.toString())
        val (copyCode, records) = root.exec(script)
        File(backup, "copy-records.private.tsv").writeText(records)
        phase("COPY_FINISHED_VALIDATING")
        check(copyCode == 0) { "Copy consistency failed" }
        val entries = records.lineSequence().filter(String::isNotBlank).map { line ->
            val parts = line.split('\t', limit = 4)
            check(parts.size == 4)
            BackupEntry(parts[0], parts[2].substringBefore(':').toLong(), parts[1], parts[2] + ":" + parts[3])
        }.toList()
        check(entries.size == paths.size)
        // Final all-source pass detects any restart during the copy batch.
        phase("FINAL_SOURCE_VALIDATION")
        val final = root.exec("for p in " + paths.joinToString(" ", transform = ::q) + "; do sha256sum \"\$p\" || exit 1; done")
        check(final.first == 0)
        val finalHashes = final.second.lines().filter(String::isNotBlank).map { it.substringBefore(' ') }
        check(finalHashes == entries.map { it.sha256 }) { "Source changed during snapshot" }
        val after = root.exec("find ${q(base)} -maxdepth 1 -type f \\( -name '*.db' -o -name '*.db-*' -o -name '*.db.*' \\) | sort")
        check(after.first == 0 && after.second == list) { "Database inventory changed" }
        val manifest = BackupManifest(accountId = id, androidUserId = account.androidUserId, packageName = account.packageName,
            accountHash = account.accountHash, sourceRoot = account.rootPath, createdAt = time, entries = entries)
        File(backup, "manifest.json").writeText(Json { prettyPrint = true }.encodeToString(manifest))
        // Stage a restore from the immutable backup, and hash-check before promotion.
        phase("RESTORING_ISOLATED_COPY")
        val staging = File(ws.dir(id), "raw.pending-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            for ((index, entry) in entries.withIndex()) {
                checkCancelled()
                onProgress("RESTORING_ISOLATED_COPY", index, entries.size)
                val relative = entry.relativePath
                val name = when {
                    relative.startsWith("MicroMsg/${account.accountHash}/") -> relative.substringAfterLast('/')
                    relative.startsWith("shared_prefs/") -> "prefs/${relative.substringAfterLast('/')}"
                    relative == "files/KeyInfo.bin" -> "KeyInfo.bin"
                    else -> "config/${relative.substringAfterLast('/')}"
                }
                val dest = File(staging, name).apply { parentFile.mkdirs() }
                File(files, relative).copyTo(dest)
                check(sha(dest) == entry.sha256) { "Isolated restore hash mismatch" }
            }
            checkCancelled()
            val old = File(ws.dir(id), "raw.previous-$time-${UUID.randomUUID()}")
            val raw = ws.raw(id)
            check(raw.renameTo(old)) { "Preserving prior snapshot failed" }
            if (!staging.renameTo(raw)) { old.renameTo(raw); error("Snapshot promotion failed") }
            File(backup, "RESTORE_HASH_VERIFIED").writeText("verified\n")
            // Commit is finished: cancellation after this point must not report rollback.
            stateFile!!.writeText("COMPLETE\n")
            onProgress("COMPLETE", entries.size, entries.size)
            // Retain previous raw separately; no backup is removed by cache clearing.
        } finally { staging.deleteRecursively() }
        true
        }.onFailure { error ->
            val stage=stateFile?.takeIf { it.isFile }?.readText()?.trim().orEmpty()
            lastFailure = if (error is java.util.concurrent.CancellationException) "CANCELLED" else "${error.javaClass.simpleName}@$stage"
            stateFile?.parentFile?.let { File(it,"failure.private.txt").writeText(error.stackTraceToString()) }
            stateFile?.writeText(if (cancelled()) "CANCELLED\n" else "FAILED:$lastFailure\n")
        }.getOrDefault(false)
    }
}
