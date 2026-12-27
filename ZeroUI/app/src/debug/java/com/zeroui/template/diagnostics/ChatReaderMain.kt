package com.zeroui.template.diagnostics

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import com.zeroui.template.wechat.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Reproducible synthetic ordering/raw-content tests plus read-only real-snapshot checks. */
object ChatReaderMain {
    @JvmStatic fun main(args: Array<String>) {
        val project = File(args.single()).canonicalFile
        val base = File(project,"work/chat-reader/${UUID.randomUUID()}").apply { mkdirs() }
        val state = File(project,"tests/results/p3-chat-reader.state")
        fun phase(value: String) { state.writeText(value+"\n"); println("PHASE=$value") }
        phase("SYNTHETIC_SETUP")
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = base
            override fun getApplicationContext(): Context = this
        }
        val ws = Workspace(context,base)
        val plain = File(base,"fixture.db")
        val raw = "wxid_fixture:\n<msg><appmsg><title><![CDATA[音乐 &amp; 原文]]></title><type>3</type><url>https://fixture.invalid/</url></appmsg></msg>"
        phase("SYNTHETIC_COPY")
        File(project,"work/chat-reader/fixture.db").copyTo(plain)
        phase("SYNTHETIC_QUERIES")
        ChatDb(plain).use { db ->
            check(db.older("room@chatroom",null,20).map { it.msgId } == listOf(20L,30L,40L,10L))
            check(db.older("room@chatroom",40,20).map { it.msgId } == listOf(20L,30L))
            check(db.newer("room@chatroom",20,20).map { it.msgId } == listOf(30L,40L,10L))
            check(db.window("room@chatroom",40,1,1).map { it.msgId } == listOf(30L,40L,10L))
            check(db.window("other",40).isEmpty())
            check(db.firstAtOrAfter("room@chatroom",1000) == 20L)
            check(db.firstAtOrAfter("room@chatroom",1001) == 40L)
            check(db.firstAtOrAfter("room@chatroom",4000) == null)
            check(db.searchMessageIds("room@chatroom","needle") == listOf(20L,10L))
            check(db.searchMessageIds("room@chatroom","%_\\") == listOf(30L))
            val card = db.window("room@chatroom",40).single { it.msgId == 40L }
            check(card.rawContent == raw)
            check(card.content.raw == raw.substringAfter('\n'))
            check(card.content.title == "音乐 &amp; 原文")
            val visited = mutableListOf<Long>()
            db.forEachMessage("room@chatroom") { visited += it.msgId }
            check(visited == listOf(10L,20L,30L,40L))
        }
        phase("MEDIA_ACCOUNT_ISOLATION")
        val root = object : RootChannel() {
            override fun exec(script: String): Pair<Int,String> = error("Synthetic media test must not invoke shell")
        }
        val accountHash = "b".repeat(32)
        val rootId = "u999_com.tencent.mm_$accountHash"
        ws.writeMeta(AccountMeta(rootId,source = Source.Root.name,accountHash = accountHash,androidUserId = 999))
        val cached = File(ws.cache(rootId),"image2/ab/cd/abcd.jpg").apply { parentFile!!.mkdirs(); writeText("fixture image") }
        val media = MediaResolver(ws,root)
        check(media.resolve(rootId,listOf("image2/ab/cd/abcd.jpg")) == cached)
        ws.writeMeta(ws.readMeta(rootId)!!.copy(androidUserId = 0))
        check(media.resolve(rootId,listOf("image2/ab/cd/abcd.jpg")) == null)
        val other = "import_fixture_${accountHash}"
        ws.writeMeta(AccountMeta(other,accountHash = accountHash))
        check(media.resolve(other,listOf("image2/ab/cd/abcd.jpg")) == null)
        fun digest(file: File): ByteArray {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input -> val b = ByteArray(1048576); while(true) { val n = input.read(b); if(n < 0) break; hash.update(b,0,n) } }
            return hash.digest()
        }
        phase("REAL_SNAPSHOT_FINGERPRINT_BEFORE")
        val real = File(project,"work/android-runtime-check/wx").listFiles()!!.first { File(it,"plain.db").isFile }.resolve("plain.db")
        val before = digest(real)
        var sampleCards = 0
        phase("REAL_SNAPSHOT_QUERIES")
        ChatDb(real).use { db ->
            for(session in db.sessions().take(6)) {
                val messages = db.older(session.talker,null,200)
                check(messages.zipWithNext().all { (a,b) -> a.time < b.time || (a.time == b.time && a.msgId < b.msgId) })
                for(m in messages) if((m.type and 65535) == 49) { check(m.rawContent.isNotEmpty() && m.content.raw != null); sampleCards++ }
                val target = messages.getOrNull(messages.size/2) ?: continue
                check(db.window(session.talker,target.msgId).any { it.msgId == target.msgId })
                check(db.firstAtOrAfter(session.talker,target.time) != null)
            }
        }
        phase("REAL_SNAPSHOT_FINGERPRINT_AFTER")
        check(before.contentEquals(digest(real)))
        val report = """{"status":"PASS","chronological_paging_with_duplicate_dates":true,"date_jump_boundaries":true,"search_literal_wildcards_and_scope":true,"raw_group_card_exact":true,"export_traversal_no_omission":true,"user999_media_identity":true,"media_account_mismatch_rejected":true,"real_snapshot_cards_checked":$sampleCards,"real_snapshot_unchanged":true,"live_wechat_accessed":false}"""
        File(project,"tests/results/p3-chat-reader.json").writeText(report+"\n")
        phase("COMPLETE")
        println(report)
    }
}
