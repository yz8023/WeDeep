package com.zeroui.template.diagnostics

import android.content.Context
import android.content.ContextWrapper
import com.zeroui.template.wechat.*
import java.io.File
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Synthetic fixtures only; no live account path or credential lookup. */
object IsolationFaultMain {
    @JvmStatic fun main(args: Array<String>) {
        val project = File(args.single()).canonicalFile
        val run = File(project, "work/isolation-faults/${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = run
            override fun getApplicationContext(): Context = this
        }
        val ws = Workspace(context, run)
        val source = File(run, "fixture").apply { mkdirs() }
        val accountHash = "a".repeat(32)
        val id = "u0_com.tencent.mm_$accountHash"
        val sourceDb = File(source, "MicroMsg/$accountHash/EnMicroMsg.db").apply { parentFile.mkdirs(); writeBytes(ByteArray(2048) { (it % 127).toByte() }) }
        val sourceBefore = sourceDb.readBytes()
        var mode = "ok"
        val root = object : RootChannel() {
            override fun identity(id: String) = super.identity(id).copy(rootPath = source.path)
            override fun exec(script: String): Pair<Int, String> {
                if (script.startsWith("am force-stop") || script.startsWith("ps -A")) return 0 to ""
                if (mode == "copy-failure" && script.startsWith("set -eu")) return 8 to ""
                if (mode == "changed-source" && script.startsWith("for p in") && script.contains("sha256sum")) return 0 to ("0".repeat(64) + "  ignored\n")
                val p = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                return p.waitFor() to out
            }
        }
        root.pullCredentials(id, ws)
        check(SnapshotBackup(root, ws).capture(id))
        val active = ws.rawDb(id).readBytes()
        check(active.contentEquals(sourceBefore))
        var cancel = false
        check(!SnapshotBackup(root, ws).capture(id, { cancel }) { phase, _, _ -> if (phase == "RESTORING_ISOLATED_COPY") cancel = true })
        check(ws.rawDb(id).readBytes().contentEquals(active))
        for (failure in listOf("copy-failure", "changed-source")) {
            mode = failure
            check(!SnapshotBackup(root, ws).capture(id))
            check(ws.rawDb(id).readBytes().contentEquals(active))
        }
        mode = "ok"
        check(SnapshotBackup(root, ws).capture(id))
        check(sourceDb.readBytes().contentEquals(sourceBefore))
        val backups = File(ws.backupRoot,id).listFiles()!!.toList()
        check(backups.count { File(it,"STATE").readText().trim() == "COMPLETE" } == 2)
        check(backups.count { File(it,"STATE").readText().trim() == "CANCELLED" } == 1)
        check(backups.count { File(it,"STATE").readText().startsWith("FAILED:") } == 2)
        check(backups.filter { File(it,"STATE").readText().trim() == "COMPLETE" }.all { File(it,"RESTORE_HASH_VERIFIED").isFile })

        val importer = ImportChannel(null, ws)
        val first = importer.importStream(ByteArrayInputStream(sourceBefore)).accounts.single()
        val second = importer.importStream(ByteArrayInputStream(sourceBefore)).accounts.single()
        check(first != second)
        check(ws.rawDb(first).readBytes().contentEquals(sourceBefore))
        fun archive(entries: List<Pair<String, ByteArray>>): ByteArray = ByteArrayOutputStream().use { bytes ->
            ZipOutputStream(bytes).use { zip -> for ((name,value) in entries) { zip.putNextEntry(ZipEntry(name)); zip.write(value); zip.closeEntry() } }
            bytes.toByteArray()
        }
        val mixed = buildList {
            for (user in listOf(0,999)) {
                val base = "data/user/$user/com.tencent.mm"
                add("$base/MicroMsg/$accountHash/EnMicroMsg.db" to sourceBefore)
                add("$base/shared_prefs/auth_info_key_prefs.xml" to "<map><string name=\"fixture\">$user</string></map>".toByteArray())
                add("$base/files/KeyInfo.bin" to "fixture-$user".toByteArray())
            }
        }
        val isolated = importer.importStream(ByteArrayInputStream(archive(mixed))).accounts
        check(isolated.size == 2 && isolated.distinct().size == 2)
        isolated.forEachIndexed { index, account ->
            val user = if(index == 0) 0 else 999
            check(ws.keyInfo(account).readText() == "fixture-$user")
            check(File(ws.prefsDir(account),"auth_info_key_prefs.xml").readText().contains(">$user<"))
            check(ws.readMeta(account)!!.accountHash == accountHash)
            check(!ws.plain(account).exists())
        }
        val beforeAccounts = ws.accounts().toSet()
        val malicious = archive(listOf("../EnMicroMsg.db" to sourceBefore))
        check(runCatching { importer.importStream(ByteArrayInputStream(malicious)) }.isFailure)
        val interrupted = archive(listOf("EnMicroMsg.db" to sourceBefore))
        check(runCatching { importer.importStream(ByteArrayInputStream(interrupted)) { error("synthetic interruption") } }.isFailure)
        check(ws.accounts().toSet() == beforeAccounts)
        check(ws.root.listFiles()!!.none { it.name.startsWith("_import-") })
        val report = """{"status":"PASS","synthetic_snapshot_success":true,"mid_restore_cancel_preserves_active":true,"copy_failure_preserves_active":true,"source_change_rejected":true,"retry_after_failure":true,"bare_import_unique":true,"same_hash_two_user_credentials_isolated":true,"traversal_rejected":true,"interrupted_import_atomic":true,"source_unchanged":true,"live_wechat_accessed":false}"""
        File(project,"tests/results/p1-isolation-faults.json").writeText(report+"\n")
        println(report)
    }
}
