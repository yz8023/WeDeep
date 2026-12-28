package com.zeroui.template.wechat

import android.content.ContentValues
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import app.wedeep.core.media.MediaPaths
import app.wedeep.core.model.TimeAdjustment
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.TimeZone
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

/** All writes are confined to an independent draft. plain.db remains the verified baseline. */
data class EditScope(val talker: String? = null, val messageIds: Set<Long>? = null) {
    init { require(messageIds == null || messageIds.isNotEmpty()) { "Empty message selection" } }
    val label: String get() = when { messageIds != null -> "消息选择 ${messageIds.size} 条"; talker != null -> "当前会话"; else -> "当前账号全部" }
}
data class EditRow(val msgId: Long, val talker: String, val time: Long, val type: Int)
data class TimePreviewRow(val msgId: Long, val before: Long, val after: Long)
data class TimeEditPreview(val token: String, val account: String, val scope: String, val zone: String,
    val count: Int, val changed: Int, val samples: List<TimePreviewRow>, val beforeMin: Long, val beforeMax: Long,
    val afterMin: Long, val afterMax: Long)
data class EditOperation(val id: String, val kind: String, val createdAt: Long, val count: Int, val remaining: Int)
class EditConflict(message: String) : IllegalStateException(message)

class ChatEditorRepository(private val hub: WeChatHub) {
    private companion object {
        const val MaxImageBytes = 25L * 1024 * 1024
        const val MaxVideoBytes = 200L * 1024 * 1024
    }

    private val ws get() = hub.workspace
    private data class Change(val id: Long, val talker: String, val before: Long, val after: Long, val fingerprint: String)
    private data class Ticket(val preview: TimeEditPreview, val revision: Long, val epoch: Int, val scope: EditScope, val summaries: Map<String,JsonObject?>, val rows: List<Change>, val createdAt: Long)
    private val tickets = linkedMapOf<String, Ticket>()
    private fun draft(account: String) = File(ws.dir(account), "editing/draft.db")
    private fun hash(file: File): String = file.inputStream().use { input ->
        val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(65536)
        while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun guard(account: String, cancelled: () -> Boolean) {
        check(!cancelled() && !Thread.currentThread().isInterrupted) { "Edit cancelled" }
        check(hub.current.value == account && !hub.prepareState.value.running) { "Account changed or preparation running" }
    }
    private fun scalar(db: SQLiteDatabase, sql: String, args: Array<String>? = null): String =
        db.rawQuery(sql, args).use { check(it.moveToFirst()); it.getString(0) }
    private fun open(account: String, cancelled: () -> Boolean): SQLiteDatabase {
        guard(account, cancelled)
        check(ws.readMeta(account)?.hash == account && ws.plain(account).isFile) { "Verified baseline missing" }
        val file = draft(account)
        if (file.isFile) discardIfStale(account, file)
        if (!file.isFile) {
            check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
            val pending = File(file.parentFile, "draft.pending")
            pending.delete()
            val source = ws.plain(account)
            val stamp = hash(source)
            check(file.parentFile!!.usableSpace > source.length() * 2 + 32L * 1024 * 1024) { "Insufficient draft space" }
            try {
                source.inputStream().use { input -> pending.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    while (true) { guard(account, cancelled); val n = input.read(buffer); if (n < 0) break; output.write(buffer,0,n) }
                    output.fd.sync()
                } }
                check(hash(pending) == stamp && hash(source) == stamp) { "Baseline changed while copying" }
                SQLiteDatabase.openDatabase(pending.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
                    check(scalar(db, "PRAGMA integrity_check") == "ok") { "Draft integrity failure" }
                    check(scalar(db, "SELECT count(*) FROM sqlite_master WHERE name LIKE '__wd_%'") == "0") { "Reserved edit schema exists" }
                    check(scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='trigger' AND tbl_name IN ('message','rconversation')") == "0") { "Unsupported message triggers" }
                    check(scalar(db,"PRAGMA journal_mode=DELETE").equals("delete",ignoreCase=true))
                    db.execSQL("PRAGMA synchronous=FULL")
                    db.beginTransaction()
                    try {
                        db.execSQL("CREATE TABLE __wd_meta(account TEXT NOT NULL,baseline TEXT NOT NULL,revision INTEGER NOT NULL)")
                        db.execSQL("INSERT INTO __wd_meta VALUES(?,?,0)",arrayOf(account,stamp))
                        db.execSQL("CREATE TABLE __wd_ops(seq INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT UNIQUE NOT NULL,kind TEXT NOT NULL,created INTEGER NOT NULL,label TEXT NOT NULL,zone TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE __wd_changes(op TEXT NOT NULL,msgId INTEGER NOT NULL,talker TEXT NOT NULL,beforeTime INTEGER NOT NULL,afterTime INTEGER NOT NULL,beforeHash TEXT NOT NULL,afterHash TEXT NOT NULL,reverted INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(op,msgId))")
                        db.execSQL("CREATE TABLE __wd_summary(op TEXT NOT NULL,username TEXT NOT NULL,beforeJson TEXT NOT NULL,afterJson TEXT NOT NULL,PRIMARY KEY(op,username))")
                        db.setTransactionSuccessful()
                    } finally { db.endTransaction() }
                }
                guard(account, cancelled)
                check(pending.renameTo(file)) { "Draft promotion failed" }
            } finally { pending.delete(); File(pending.path+"-journal").delete() }
        }
        val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
        try {
            check(scalar(db,"SELECT account FROM __wd_meta") == account) { "Draft identity mismatch" }
            check(scalar(db,"SELECT baseline FROM __wd_meta") == hash(ws.plain(account))) { "Baseline replaced; keep draft for recovery" }
            db.execSQL("PRAGMA synchronous=FULL")
            return db
        } catch(e: Exception) { db.close(); throw e }
    }
    /**
     * A draft built from an older baseline (the account was read again) is rebuilt when it holds
     * no unrestored edits. When it does, it is kept and the caller must confirm a discard.
     */
    private fun discardIfStale(account: String, file: File) {
        val (baseline, pending) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            runCatching { scalar(db, "SELECT baseline FROM __wd_meta") }.getOrNull() to
                runCatching { scalar(db, "SELECT count(*) FROM __wd_changes WHERE reverted=0").toInt() }.getOrDefault(0)
        }
        if (baseline == null || baseline == hash(ws.plain(account))) return
        check(pending == 0) {
            "Baseline replaced: 原始副本在重新读取后已更新，草稿中仍有 $pending 条未恢复的修改。请先恢复这些修改，或选择「放弃草稿并重建」。"
        }
        file.delete()
        File(file.path + "-journal").delete()
    }

    /** Deletes the draft after explicit user confirmation; the next open rebuilds it from the verified baseline. */
    @Synchronized fun discardDraft(account: String) {
        guard(account) { false }
        tickets.entries.removeAll { it.value.preview.account == account }
        val file = draft(account)
        file.delete()
        File(file.path + "-journal").delete()
        File(file.path + "-wal").delete()
        File(file.parentFile, "draft.pending").delete()
    }

    /** Canonical type-aware row fingerprint includes every column, not only the edited timestamp. */
    private fun fingerprint(c: Cursor): String {
        val md = MessageDigest.getInstance("SHA-256")
        for(i in 0 until c.columnCount) {
            val type = c.getType(i)
            val data = when(type) { Cursor.FIELD_TYPE_NULL -> byteArrayOf(); Cursor.FIELD_TYPE_BLOB -> c.getBlob(i); else -> c.getString(i).toByteArray(Charsets.UTF_8) }
            md.update("${c.getColumnName(i)}:$type:${data.size}:".toByteArray()); md.update(data)
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun rowHash(db: SQLiteDatabase, id: Long): String = db.rawQuery("SELECT * FROM message WHERE msgId=?",arrayOf(id.toString())).use {
        if(!it.moveToFirst()) throw EditConflict("Message missing: $id")
        fingerprint(it)
    }
    private fun queryScope(db: SQLiteDatabase, scope: EditScope, block: (Cursor) -> Unit) {
        val conditions=buildList { if(scope.talker != null) add("talker=?"); scope.messageIds?.let { ids -> require(ids.size<=100000) { "Selection exceeds 100000 IDs" }; add("msgId IN (${ids.joinToString(",")})") } }
        val where = if(conditions.isEmpty()) "" else " WHERE "+conditions.joinToString(" AND ")
        db.rawQuery("SELECT * FROM message$where ORDER BY createTime,msgId",scope.talker?.let { arrayOf(it) }).use { c ->
            val id = c.getColumnIndexOrThrow("msgId")
            var matched = 0
            while(c.moveToNext()) if(scope.messageIds == null || c.getLong(id) in scope.messageIds) { matched++; block(c) }
            if(scope.messageIds != null && matched != scope.messageIds.size) throw EditConflict("Selected messages missing or outside conversation")
        }
    }
    @Synchronized fun rows(account: String, scope: EditScope, limit: Int = 200, offset: Int = 0): List<EditRow> = open(account) { false }.use { db ->
        require(limit in 1..1000 && offset >= 0)
        val out = arrayListOf<EditRow>(); var position=0
        queryScope(db,scope) { c -> if(position++ >= offset && out.size < limit) out += EditRow(c.getLong(c.getColumnIndexOrThrow("msgId")),c.getString(c.getColumnIndexOrThrow("talker")),c.getLong(c.getColumnIndexOrThrow("createTime")),c.getInt(c.getColumnIndexOrThrow("type"))) }
        out
    }
    @Synchronized fun preview(account: String, scope: EditScope, adjustment: TimeAdjustment, zone: String,
        cancelled: () -> Boolean = { false }): TimeEditPreview = open(account,cancelled).use { db ->
        val changes = arrayListOf<Change>()
        queryScope(db,scope) { c ->
            guard(account,cancelled)
            val before = c.getLong(c.getColumnIndexOrThrow("createTime"))
            changes += Change(c.getLong(c.getColumnIndexOrThrow("msgId")),c.getString(c.getColumnIndexOrThrow("talker")),before,adjustment.apply(before,zone),fingerprint(c))
        }
        require(changes.isNotEmpty()) { "No messages selected" }
        val p = TimeEditPreview(UUID.randomUUID().toString(),account,scope.label,zone,changes.size,changes.count { it.before != it.after },
            changes.take(8).map { TimePreviewRow(it.id,it.before,it.after) },changes.minOf { it.before },changes.maxOf { it.before },changes.minOf { it.after },changes.maxOf { it.after })
        tickets.entries.removeAll { System.currentTimeMillis()-it.value.createdAt > 15*60000 }
        while(tickets.size >= 4) tickets.remove(tickets.keys.first())
        tickets[p.token] = Ticket(p,scalar(db,"SELECT revision FROM __wd_meta").toLong(),hub.revision.value,scope.copy(messageIds=scope.messageIds?.toSet()),changes.map { it.talker }.distinct().associateWith { summary(db,it) },changes,System.currentTimeMillis())
        p
    }
    private fun operation(db: SQLiteDatabase, kind: String, label: String, zone: String): String {
        val id = UUID.randomUUID().toString()
        db.execSQL("INSERT INTO __wd_ops(id,kind,created,label,zone) VALUES(?,?,?,?,?)",arrayOf<Any?>(id,kind,System.currentTimeMillis(),label,zone))
        return id
    }
    /** Removes an inserted message after checking it is still exactly as it was sent. */
    private fun undoSend(db: SQLiteDatabase, row: Change) {
        if(rowHash(db,row.id) != row.fingerprint) throw EditConflict("Sent message changed: ${row.id}")
        db.compileStatement("DELETE FROM message WHERE msgId=? AND talker=?").use { s ->
            s.bindLong(1,row.id); s.bindString(2,row.talker)
            if(s.executeUpdateDelete() != 1) throw EditConflict("Sent message conflict: ${row.id}")
        }
    }
    private fun change(db: SQLiteDatabase, op: String, row: Change) {
        if(rowHash(db,row.id) != row.fingerprint) throw EditConflict("Message changed: ${row.id}")
        db.compileStatement("UPDATE message SET createTime=? WHERE msgId=? AND createTime=? AND talker=?").use { s ->
            s.bindLong(1,row.after); s.bindLong(2,row.id); s.bindLong(3,row.before); s.bindString(4,row.talker)
            if(s.executeUpdateDelete() != 1) throw EditConflict("Message conflict: ${row.id}")
        }
        db.execSQL("INSERT INTO __wd_changes(op,msgId,talker,beforeTime,afterTime,beforeHash,afterHash) VALUES(?,?,?,?,?,?,?)",arrayOf<Any?>(op,row.id,row.talker,row.before,row.after,row.fingerprint,rowHash(db,row.id)))
    }
    /** Only the proven conversation timestamp is adjusted. Proprietary flag/digest semantics stay untouched. */
    private fun summary(db: SQLiteDatabase, talker: String): JsonObject? {
        if(scalar(db,"SELECT count(*) FROM sqlite_master WHERE type='table' AND name='rconversation'") == "0") return null
        val hasTime = db.rawQuery("PRAGMA table_info(rconversation)",null).use { c -> var found=false; while(c.moveToNext()) if(c.getString(1)=="conversationTime") found=true; found }
        if(!hasTime) return null
        return db.rawQuery("SELECT conversationTime FROM rconversation WHERE username=?",arrayOf(talker)).use { c ->
            if(!c.moveToFirst()) null else buildJsonObject { put("conversationTime",if(c.isNull(0)) JsonNull else JsonPrimitive(c.getLong(0))) }
        }
    }
    private fun syncSummaries(db: SQLiteDatabase, op: String, talkers: Set<String>) {
        for(talker in talkers) {
            val before = summary(db,talker) ?: continue
            val last = scalar(db,"SELECT max(createTime) FROM message WHERE talker=?",arrayOf(talker)).toLong()
            db.execSQL("UPDATE rconversation SET conversationTime=? WHERE username=?",arrayOf<Any?>(last,talker))
            val after = summary(db,talker)!!
            if(before != after) db.execSQL("INSERT INTO __wd_summary VALUES(?,?,?,?)",arrayOf(op,talker,before.toString(),after.toString()))
        }
    }
    @Synchronized fun apply(preview: TimeEditPreview, cancelled: () -> Boolean = { false }): String {
        val ticket = tickets.remove(preview.token) ?: error("Preview expired; create a new preview")
        require(ticket.preview == preview && System.currentTimeMillis()-ticket.createdAt <= 15*60000) { "Preview mismatch or expired" }
        check(ticket.epoch == hub.revision.value) { "Account context changed; refresh preview" }
        require(preview.changed > 0) { "No timestamp changes" }
        return open(preview.account,cancelled).use { db ->
            db.beginTransaction()
            try {
                if(scalar(db,"SELECT revision FROM __wd_meta").toLong() != ticket.revision) throw EditConflict("Draft revision changed")
                var selectedCount=0
                queryScope(db,ticket.scope) { selectedCount++ }
                if(selectedCount != preview.count) throw EditConflict("Selection changed since preview")
                for((talker,expected) in ticket.summaries) if(summary(db,talker) != expected) throw EditConflict("Conversation changed since preview")
                val op = operation(db,"EDIT",preview.scope,preview.zone)
                for(row in ticket.rows) { guard(preview.account,cancelled); check(hub.revision.value == ticket.epoch) { "Account context changed" }; if(row.before != row.after) change(db,op,row) else if(rowHash(db,row.id) != row.fingerprint) throw EditConflict("Unchanged row altered") }
                syncSummaries(db,op,ticket.rows.mapTo(linkedSetOf()) { it.talker })
                guard(preview.account,cancelled)
                check(hub.revision.value == ticket.epoch) { "Account context changed" }
                db.execSQL("UPDATE __wd_meta SET revision=revision+1")
                db.setTransactionSuccessful(); op
            } finally { db.endTransaction() }
        }
    }
    /**
     * Adds one outgoing text message to the edit copy. The row is cloned from the newest message of
     * [talker] so every other column keeps a valid shape; it reaches WeChat only through write-back.
     */
    @Synchronized fun sendText(account: String, talker: String, text: String, cancelled: () -> Boolean = { false }): Long {
        val body = text.trim()
        require(body.isNotEmpty() && body.length <= 2000) { "消息内容为空或超过 2000 字" }
        return open(account, cancelled).use { db ->
            db.beginTransaction()
            try {
                guard(account, cancelled)
                val values = db.rawQuery("SELECT * FROM message WHERE talker=? ORDER BY createTime DESC, msgId DESC LIMIT 1", arrayOf(talker)).use { c ->
                    if(!c.moveToFirst()) null else ContentValues().also { DatabaseUtils.cursorRowToContentValues(c, it) }
                } ?: error("该会话没有可参照的消息结构，无法发送")
                val now = System.currentTimeMillis()
                val id = db.rawQuery("SELECT coalesce(max(msgId),0)+1 FROM message", null).use { c -> c.moveToFirst(); c.getLong(0) }
                values.put("msgId", id)
                if(values.containsKey("msgSvrId")) values.put("msgSvrId", -now - id)
                values.put("type", 1)
                values.put("isSend", 1)
                values.put("createTime", now)
                values.put("talker", talker)
                values.put("content", body)
                if(values.containsKey("imgPath")) values.put("imgPath", "")
                for(blob in listOf("lvbuffer", "payload")) if(values.containsKey(blob)) values.putNull(blob)
                db.insertOrThrow("message", null, values)
                val op = operation(db, "SEND", body.take(12), TimeZone.getDefault().id)
                db.execSQL("INSERT INTO __wd_changes(op,msgId,talker,beforeTime,afterTime,beforeHash,afterHash,reverted) VALUES(?,?,?,?,?,?,?,0)",
                    arrayOf<Any?>(op, id, talker, 0L, now, "", rowHash(db, id)))
                db.execSQL("UPDATE __wd_meta SET revision=revision+1")
                db.setTransactionSuccessful()
                id
            } finally { db.endTransaction() }
        }
    }

    /**
     * Copies a picture or video into the account media folder and writes a sent message that
     * references it. The file is copied, not moved, so the original stays where the user chose it.
     */
    @Synchronized fun sendMedia(account: String, talker: String, source: File, video: Boolean, cancelled: () -> Boolean = { false }): Long {
        guard(account, cancelled)
        require(source.isFile && source.length() > 0) { "文件不存在或为空" }
        require(source.length() <= if (video) MaxVideoBytes else MaxImageBytes) {
            if (video) "视频超过 200 MB" else "图片超过 25 MB"
        }
        val head = ByteArray(12).let { buf -> source.inputStream().use { input -> buf.copyOf(maxOf(0, input.read(buf))) } }
        val media = ws.media(account).apply { mkdirs() }
        val md5 = md5Hex(source)
        val stored: String
        if (video) {
            require(head.size >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp") { "不是 MP4 视频" }
            stored = "$md5.mp4"
            copyAtomically(source, File(media, "video/$md5.mp4"))
            videoCover(File(media, "video/$md5.mp4"))?.let { cover -> writeBytesAtomically(File(media, "video/$md5.jpg"), cover) }
        } else {
            val jpeg = head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()
            val png = head.size >= 4 && head[0] == 0x89.toByte() && head[1] == 0x50.toByte() && head[2] == 0x4E.toByte() && head[3] == 0x47.toByte()
            require(jpeg || png) { "只支持 JPEG 与 PNG 图片" }
            stored = md5
            val dir = "image2/${md5.substring(0, 2)}/${md5.substring(2, 4)}"
            copyAtomically(source, File(media, "$dir/$md5" + if (jpeg) ".jpg" else ""))
            thumbnail(source)?.let { thumb -> writeBytesAtomically(File(media, "$dir/th_$md5"), thumb) }
        }
        guard(account, cancelled)
        return open(account, cancelled).use { db ->
            db.beginTransaction()
            try {
                guard(account, cancelled)
                val values = db.rawQuery("SELECT * FROM message WHERE talker=? ORDER BY createTime DESC, msgId DESC LIMIT 1", arrayOf(talker)).use { c ->
                    if(!c.moveToFirst()) null else ContentValues().also { DatabaseUtils.cursorRowToContentValues(c, it) }
                } ?: error("该会话没有可参照的消息结构，无法发送")
                val now = System.currentTimeMillis()
                val id = db.rawQuery("SELECT coalesce(max(msgId),0)+1 FROM message", null).use { c -> c.moveToFirst(); c.getLong(0) }
                values.put("msgId", id)
                if(values.containsKey("msgSvrId")) values.put("msgSvrId", -now - id)
                values.put("type", if (video) 43 else 3)
                values.put("isSend", 1)
                values.put("createTime", now)
                values.put("talker", talker)
                values.put("content", "")
                values.put("imgPath", stored)
                for(blob in listOf("lvbuffer", "payload")) if(values.containsKey(blob)) values.putNull(blob)
                db.insertOrThrow("message", null, values)
                val op = operation(db, "SEND", if (video) "视频" else "图片", TimeZone.getDefault().id)
                db.execSQL("INSERT INTO __wd_changes(op,msgId,talker,beforeTime,afterTime,beforeHash,afterHash,reverted) VALUES(?,?,?,?,?,?,?,0)",
                    arrayOf<Any?>(op, id, talker, 0L, now, "", rowHash(db, id)))
                db.execSQL("UPDATE __wd_meta SET revision=revision+1")
                db.setTransactionSuccessful()
                id
            } finally { db.endTransaction() }
        }
    }

    /**
     * Encodes a recorded 24 kHz PCM file to SILK, stores it under the voice folder and writes a
     * sent voice message (type 34). The stored name is random; the file name is derived from it.
     */
    @Synchronized fun sendVoice(account: String, talker: String, pcm: File, durationMs: Long, cancelled: () -> Boolean = { false }): Long {
        guard(account, cancelled)
        require(durationMs in 1000..60_000L) { "语音时长需在 1 到 60 秒之间" }
        val stored = UUID.randomUUID().toString().replace("-", "")
        val h = MessageDigest.getInstance("MD5").digest(stored.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val target = File(ws.media(account), "voice2/${h.substring(0, 2)}/${h.substring(2, 4)}/msg_$stored.amr")
        SilkEncoder.encode(pcm, target)
        guard(account, cancelled)
        return open(account, cancelled).use { db ->
            db.beginTransaction()
            try {
                guard(account, cancelled)
                val values = db.rawQuery("SELECT * FROM message WHERE talker=? ORDER BY createTime DESC, msgId DESC LIMIT 1", arrayOf(talker)).use { c ->
                    if(!c.moveToFirst()) null else ContentValues().also { DatabaseUtils.cursorRowToContentValues(c, it) }
                } ?: error("该会话没有可参照的消息结构，无法发送")
                val now = System.currentTimeMillis()
                val id = db.rawQuery("SELECT coalesce(max(msgId),0)+1 FROM message", null).use { c -> c.moveToFirst(); c.getLong(0) }
                values.put("msgId", id)
                if(values.containsKey("msgSvrId")) values.put("msgSvrId", -now - id)
                values.put("type", 34)
                values.put("isSend", 1)
                values.put("createTime", now)
                values.put("talker", talker)
                values.put("content", "<msg><voicemsg voicelength=\"$durationMs\" /></msg>")
                values.put("imgPath", stored)
                for(blob in listOf("lvbuffer", "payload")) if(values.containsKey(blob)) values.putNull(blob)
                db.insertOrThrow("message", null, values)
                val op = operation(db, "SEND", "语音", TimeZone.getDefault().id)
                db.execSQL("INSERT INTO __wd_changes(op,msgId,talker,beforeTime,afterTime,beforeHash,afterHash,reverted) VALUES(?,?,?,?,?,?,?,0)",
                    arrayOf<Any?>(op, id, talker, 0L, now, "", rowHash(db, id)))
                db.execSQL("UPDATE __wd_meta SET revision=revision+1")
                db.setTransactionSuccessful()
                id
            } finally { db.endTransaction() }
        }
    }

    /** Media files of pending sent pictures and videos, as (path below the account folder, local file). */
    fun pendingMedia(account: String): List<Pair<String, File>> {
        if (!draft(account).isFile) return emptyList()
        val stored = open(account) { false }.use { db ->
            db.rawQuery("SELECT m.type, m.imgPath FROM __wd_changes c JOIN __wd_ops o ON o.id=c.op JOIN message m ON m.msgId=c.msgId AND m.talker=c.talker WHERE o.kind='SEND' AND c.reverted=0 AND m.type IN (3,34,43)", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getInt(0) to c.getString(1).orEmpty()) }
            }
        }
        val root = ws.media(account)
        return stored.flatMap { (type, name) ->
            val candidates = when (type) {
                43 -> MediaPaths.video(name) + MediaPaths.videoThumb(name)
                34 -> MediaPaths.voice(name)
                else -> MediaPaths.image(name, true)
            }
            candidates.distinct().map { it to File(root, it) }.filter { (_, file) -> file.isFile }
        }.distinctBy { it.first }
    }

    private fun md5Hex(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun copyAtomically(source: File, target: File) {
        if (target.isFile && target.length() == source.length()) return
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".part-" + UUID.randomUUID().toString().take(8))
        source.inputStream().use { input -> temp.outputStream().use { input.copyTo(it, 64 * 1024) } }
        check(temp.renameTo(target)) { "写入媒体文件失败" }
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".part-" + UUID.randomUUID().toString().take(8))
        temp.writeBytes(bytes)
        check(temp.renameTo(target)) { "写入缩略图失败" }
    }

    /** JPEG thumbnail at most 480 px on the long side, decoded with sampling to keep memory small. */
    private fun thumbnail(source: File): ByteArray? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(source.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 960) sample *= 2
        val bitmap = android.graphics.BitmapFactory.decodeFile(source.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /** First frame of a video as JPEG, or null when the platform cannot read it. */
    private fun videoCover(video: File): ByteArray? {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(video.path)
            val frame = retriever.getFrameAtTime(0) ?: return null
            val out = java.io.ByteArrayOutputStream()
            frame.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    /** Ids of messages sent into the edit copy for [talker] that have not been restored. */
    @Synchronized fun pendingSends(account: String, talker: String): List<Long> {
        if(!draft(account).isFile) return emptyList()
        return open(account) { false }.use { db ->
            db.rawQuery("SELECT c.msgId FROM __wd_changes c JOIN __wd_ops o ON o.id=c.op WHERE o.kind='SEND' AND c.reverted=0 AND c.talker=? ORDER BY c.rowid", arrayOf(talker)).use { c ->
                buildList { while(c.moveToNext()) add(c.getLong(0)) }
            }
        }
    }

    /** The sent messages as the chat should show them; read from the draft, not from the original copy. */
    @Synchronized fun pendingMessages(account: String, talker: String): List<ChatMessage> {
        val ids = pendingSends(account, talker)
        if(ids.isEmpty()) return emptyList()
        return ChatDb(draft(account)).use { db -> ids.mapNotNull { db.message(talker, it) } }
    }

    @Synchronized fun history(account: String): List<EditOperation> = open(account) { false }.use { db ->
        db.rawQuery("SELECT o.id,o.kind,o.created,count(c.msgId),coalesce(sum(CASE WHEN c.reverted=0 THEN 1 ELSE 0 END),0) FROM __wd_ops o LEFT JOIN __wd_changes c ON o.id=c.op GROUP BY o.seq ORDER BY o.seq DESC",null).use { c ->
            buildList { while(c.moveToNext()) add(EditOperation(c.getString(0),c.getString(1),c.getLong(2),c.getInt(3),c.getInt(4))) }
        }
    }
    /** Restore a complete operation or selected messages. All conflicts roll the entire request back. */
    @Synchronized fun restore(account: String, operationId: String? = null, ids: Set<Long>? = null,
        cancelled: () -> Boolean = { false }): Int = open(account,cancelled).use { db ->
        require(ids == null || ids.isNotEmpty())
        val epoch=hub.revision.value
        db.beginTransaction()
        try {
            val operations = db.rawQuery("SELECT id FROM __wd_ops WHERE kind IN ('EDIT','SEND')"+(if(operationId != null) " AND id=?" else "")+" ORDER BY seq DESC",operationId?.let { arrayOf(it) }).use { c -> buildList { while(c.moveToNext()) add(c.getString(0)) } }
            var restored = 0
            val sendOps = db.rawQuery("SELECT id FROM __wd_ops WHERE kind='SEND'", null).use { c -> buildSet { while(c.moveToNext()) add(c.getString(0)) } }
            for(original in operations) {
                val rows = db.rawQuery("SELECT msgId,talker,afterTime,beforeTime,afterHash FROM __wd_changes WHERE op=? AND reverted=0",arrayOf(original)).use { c ->
                    buildList { while(c.moveToNext()) if(ids == null || c.getLong(0) in ids) add(Change(c.getLong(0),c.getString(1),c.getLong(2),c.getLong(3),c.getString(4))) }
                }
                if(rows.isEmpty()) continue
                db.rawQuery("SELECT username,afterJson FROM __wd_summary WHERE op=?",arrayOf(original)).use { c ->
                    while(c.moveToNext()) if(summary(db,c.getString(0)) != Json.parseToJsonElement(c.getString(1)).jsonObject) throw EditConflict("Conversation timestamp changed")
                }
                val op = operation(db,"RESTORE",original,"")
                for(row in rows) {
                    guard(account,cancelled); check(hub.revision.value == epoch) { "Account context changed" }; if(original in sendOps) undoSend(db,row) else change(db,op,row)
                    db.execSQL("UPDATE __wd_changes SET reverted=1 WHERE op=? AND msgId=?",arrayOf<Any?>(original,row.id)); restored++
                }
                // Full-operation restores recover the original summary value, with a strict CAS.
                if(ids == null) {
                    db.rawQuery("SELECT username,beforeJson,afterJson FROM __wd_summary WHERE op=?",arrayOf(original)).use { c ->
                        while(c.moveToNext()) {
                            val talker=c.getString(0); val before=Json.parseToJsonElement(c.getString(1)).jsonObject; val after=Json.parseToJsonElement(c.getString(2)).jsonObject
                            if(summary(db,talker) != after) throw EditConflict("Conversation timestamp changed")
                            val value=before.getValue("conversationTime").let { if(it == JsonNull) null else it.jsonPrimitive.long }
                            db.execSQL("UPDATE rconversation SET conversationTime=? WHERE username=?",arrayOf<Any?>(value,talker))
                            db.execSQL("INSERT INTO __wd_summary VALUES(?,?,?,?)",arrayOf(op,talker,after.toString(),before.toString()))
                        }
                    }
                } else {
                    syncSummaries(db,op,rows.mapTo(linkedSetOf()) { it.talker })
                    for(talker in rows.mapTo(linkedSetOf()) { it.talker }) summary(db,talker)?.let {
                        db.execSQL("UPDATE __wd_summary SET afterJson=? WHERE op=? AND username=?",arrayOf(it.toString(),original,talker))
                    }
                }
            }
            require(restored > 0) { "No active edits to restore" }
            guard(account,cancelled)
            check(hub.revision.value == epoch) { "Account context changed" }
            db.execSQL("UPDATE __wd_meta SET revision=revision+1")
            db.setTransactionSuccessful(); tickets.clear(); restored
        } finally { db.endTransaction() }
    }
    /** Current draft revision; creates the draft from the verified baseline when missing. */
    @Synchronized fun revision(account: String): Long = open(account) { false }.use { db ->
        scalar(db, "SELECT revision FROM __wd_meta").toLong()
    }

    /** True when at least one EDIT operation still has unrestored changes. */
    @Synchronized fun hasUnrestoredEdits(account: String): Boolean =
        history(account).any { (it.kind == "EDIT" || it.kind == "SEND") && it.remaining > 0 }

    /** A message whose stored time looks wrong, with the value to restore when known. */
    data class TimeIssue(
        val msgId: Long,
        val talker: String,
        val current: Long,
        val suggested: Long?,
        val reason: String,
    )

    /**
     * Finds messages whose time is implausible or still carries an unrestored edit.
     * Messages are ordered by msgId (write order), so the suggested value is placed on the
     * real timeline: between the nearest normal message before it and the nearest normal one
     * after it in the same conversation. Anomalous neighbours are skipped.
     */
    @Synchronized fun detectTimeIssues(account: String, scope: EditScope, cancelled: () -> Boolean = { false }): List<TimeIssue> {
        val now = System.currentTimeMillis()
        val zone = TimeZone.getDefault().id
        return open(account, cancelled).use { db ->
            val originals = HashMap<Long, Long>()
            db.rawQuery("SELECT msgId, beforeTime FROM __wd_changes WHERE reverted=0 ORDER BY rowid", null).use { c ->
                while (c.moveToNext()) originals.putIfAbsent(c.getLong(0), c.getLong(1))
            }
            // Pass 1: which conversations are touched by the scope.
            val talkers = LinkedHashSet<String>()
            queryScope(db, scope) { c -> talkers += c.getString(c.getColumnIndexOrThrow("talker")) }
            val issues = ArrayList<TimeIssue>()
            for (talker in talkers.sorted()) {
                guard(account, cancelled)
                // Pass 2: the whole conversation in write order, so neighbours are real neighbours.
                data class Row(val id: Long, val time: Long, val reason: String?)
                val rows = ArrayList<Row>()
                db.rawQuery("SELECT msgId, createTime FROM message WHERE talker=? ORDER BY msgId", arrayOf(talker)).use { c ->
                    while (c.moveToNext()) {
                        guard(account, cancelled)
                        val id = c.getLong(0)
                        val current = c.getLong(1)
                        val original = originals[id]
                        val year = Calendar.getInstance().apply { timeInMillis = current }.get(Calendar.YEAR)
                        val reason = when {
                            original != null && original != current -> "曾被修改，原记录时间为 ${formatTime(original, zone)}"
                            current > now + 86_400_000L -> "时间晚于当前时间"
                            year < 2009 -> "时间早于微信上线年份"
                            else -> null
                        }
                        rows += Row(id, current, reason)
                    }
                }
                val scoped = scope.messageIds
                rows.forEachIndexed { index, row ->
                    if (row.reason == null) return@forEachIndexed
                    if (scoped != null && row.id !in scoped) return@forEachIndexed
                    val prev = rows.subList(0, index).lastOrNull { it.reason == null }?.time
                    val next = rows.subList(index + 1, rows.size).firstOrNull { it.reason == null }?.time
                    var suggested = when {
                        originals[row.id] != null && originals[row.id] != row.time -> originals[row.id]!!
                        prev != null -> prev + 1000
                        next != null -> next - 1000
                        else -> now
                    }
                    if (next != null && suggested > next) suggested = next - 1000
                    issues += TimeIssue(row.id, talker, row.time, suggested, row.reason)
                }
            }
            issues.sortedWith(compareBy({ it.talker }, { it.msgId }))
        }
    }

    /** Restores every suggested value of [issues] in one transaction. */
    @Synchronized fun repairTimeIssues(account: String, issues: List<TimeIssue>, cancelled: () -> Boolean = { false }): Int {
        val actionable = issues.filter { it.suggested != null && it.suggested != it.current }
        require(actionable.isNotEmpty()) { "没有可修复的时间" }
        return open(account, cancelled).use { db ->
            db.beginTransaction()
            try {
                val op = operation(db, "REPAIR", "异常时间修复", TimeZone.getDefault().id)
                var repaired = 0
                for (issue in actionable) {
                    guard(account, cancelled)
                    val row = db.rawQuery("SELECT createTime, talker FROM message WHERE msgId=?", arrayOf(issue.msgId.toString())).use { c ->
                        if (c.moveToFirst()) c.getLong(0) to c.getString(1) else null
                    } ?: continue
                    if (row.first != issue.current) continue
                    val beforeHash = rowHash(db, issue.msgId)
                    db.compileStatement("UPDATE message SET createTime=? WHERE msgId=? AND createTime=?").use { s ->
                        s.bindLong(1, issue.suggested!!); s.bindLong(2, issue.msgId); s.bindLong(3, issue.current)
                        check(s.executeUpdateDelete() == 1) { "消息时间已变化：${issue.msgId}" }
                    }
                    db.execSQL(
                        "INSERT INTO __wd_changes(op,msgId,talker,beforeTime,afterTime,beforeHash,afterHash) VALUES(?,?,?,?,?,?,?)",
                        arrayOf<Any?>(op, issue.msgId, row.second, issue.current, issue.suggested, beforeHash, rowHash(db, issue.msgId)),
                    )
                    repaired++
                }
                require(repaired > 0) { "没有时间被修复" }
                syncSummaries(db, op, actionable.mapTo(linkedSetOf()) { it.talker })
                db.execSQL("UPDATE __wd_meta SET revision=revision+1")
                db.setTransactionSuccessful(); repaired
            } finally { db.endTransaction() }
        }
    }

    /** Sets the time of one message in the draft; recorded as an EDIT operation. */
    @Synchronized fun setMessageTime(account: String, msgId: Long, newTimeMs: Long, zone: String = TimeZone.getDefault().id,
        cancelled: () -> Boolean = { false }): String {
        return open(account, cancelled).use { db ->
            db.beginTransaction()
            try {
                val row = db.rawQuery("SELECT createTime, talker FROM message WHERE msgId=?", arrayOf(msgId.toString())).use { c ->
                    if (c.moveToFirst()) c.getLong(0) to c.getString(1) else null
                } ?: throw EditConflict("消息不存在：$msgId")
                if (row.first == newTimeMs) throw EditConflict("时间没有变化")
                val op = operation(db, "EDIT", "单条时间", zone)
                val beforeHash = rowHash(db, msgId)
                db.compileStatement("UPDATE message SET createTime=? WHERE msgId=? AND createTime=?").use { s ->
                    s.bindLong(1, newTimeMs); s.bindLong(2, msgId); s.bindLong(3, row.first)
                    check(s.executeUpdateDelete() == 1) { "消息时间已变化，请重试" }
                }
                db.execSQL(
                    "INSERT INTO __wd_changes(op,msgId,talker,beforeTime,afterTime,beforeHash,afterHash) VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any?>(op, msgId, row.second, row.first, newTimeMs, beforeHash, rowHash(db, msgId)),
                )
                syncSummaries(db, op, setOf(row.second))
                db.execSQL("UPDATE __wd_meta SET revision=revision+1")
                db.setTransactionSuccessful(); "已修改 1 条消息时间"
            } finally { db.endTransaction() }
        }
    }

    /** Replaces the stored content of one message; the conversation digest follows when it matches. */
    @Synchronized fun setMessageContent(account: String, msgId: Long, newContent: String,
        cancelled: () -> Boolean = { false }): String {
        return open(account, cancelled).use { db ->
            db.beginTransaction()
            try {
                val row = db.rawQuery("SELECT content, talker, createTime FROM message WHERE msgId=?", arrayOf(msgId.toString())).use { c ->
                    if (c.moveToFirst()) Triple(c.getString(0), c.getString(1), c.getLong(2)) else null
                } ?: throw EditConflict("消息不存在：$msgId")
                if (row.first == newContent) throw EditConflict("内容没有变化")
                val op = operation(db, "EDIT", "单条内容", TimeZone.getDefault().id)
                val beforeHash = rowHash(db, msgId)
                db.compileStatement("UPDATE message SET content=? WHERE msgId=? AND content=?").use { s ->
                    s.bindString(1, newContent); s.bindLong(2, msgId); s.bindString(3, row.first)
                    check(s.executeUpdateDelete() == 1) { "消息内容已变化，请重试" }
                }
                db.execSQL(
                    "INSERT INTO __wd_changes(op,msgId,talker,beforeTime,afterTime,beforeHash,afterHash) VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any?>(op, msgId, row.second, row.third, row.third, beforeHash, rowHash(db, msgId)),
                )
                if (scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='rconversation'") != "0") {
                    db.execSQL("UPDATE rconversation SET digest=? WHERE username=? AND digest=?", arrayOf<Any?>(newContent, row.second, row.first))
                }
                db.execSQL("UPDATE __wd_meta SET revision=revision+1")
                db.setTransactionSuccessful(); "已修改 1 条消息内容"
            } finally { db.endTransaction() }
        }
    }

    private fun formatTime(ms: Long, zone: String): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone(zone) }.format(Date(ms))

    /** Serializes artifact capture against preview/apply/restore. All outputs remain derived files. */
    @Synchronized fun exportEncryptedArtifact(account: String, cancelled: () -> Boolean = { false },
        progress: (String, Long, Long) -> Unit = { _, _, _ -> }): DraftArtifact =
        open(account,cancelled).use { db -> DraftArtifactBuilder(hub).build(account,db,draft(account),cancelled,progress) }

    /** Explicit access to the derived artifact for verification/export; not a live source path. */
    fun draftFile(account: String): File = draft(account)
}

/** Result of a live write-back or of building an offline install package. */
data class LiveWriteResult(
    val directory: File,
    val sha256: String,
    val revision: Long,
    val messages: Long,
    val remoteDir: String,
    /** Backup suffix used for the live files; empty for offline packages. */
    val stamp: String,
    /** True when the local snapshot was re-captured and re-decrypted after installing. */
    val refreshed: Boolean,
    val offline: Boolean,
)

/**
 * Writes the verified draft artifact back to the live WeChat database.
 *
 * The edited database is first built and round-trip verified by
 * [DraftArtifactBuilder]. It is then pushed to a staging file next to the
 * live database; the install script force-stops WeChat, backs up the current
 * db/wal/shm as `.wedeep-<stamp>`, installs the new file, restores the
 * original owner/mode/label and verifies the SHA-256. Any mismatch rolls
 * the backup back before reporting failure.
 */
class LiveWriter(private val hub: WeChatHub, private val repo: ChatEditorRepository) {
    val enabled: Boolean = true
    private val ws get() = hub.workspace

    private fun q(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    private fun sha256(file: File, cancelled: () -> Boolean): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                check(!cancelled() && !Thread.currentThread().isInterrupted) { "Write-back cancelled" }
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun guard(account: String, cancelled: () -> Boolean) {
        check(!cancelled() && !Thread.currentThread().isInterrupted) { "Write-back cancelled" }
        check(hub.current.value == account && !hub.prepareState.value.running) { "Account changed or preparation running" }
    }

    private fun remoteDir(account: String): String {
        val fromRoot = runCatching { hub.root.accountDir(account) }.getOrNull()
        if (!fromRoot.isNullOrBlank()) return fromRoot
        val meta = ws.readMeta(account)
        val base = meta?.sourceRoot.orEmpty()
        require(base.isNotBlank() && meta?.accountHash?.isNotBlank() == true) { "缺少这个账号的微信目录" }
        return "$base/MicroMsg/${meta.accountHash}"
    }

    /** Content hashes of the snapshot copies, in the same format the install scripts compute on the live files. */
    private fun liveFingerprint(account: String, cancelled: () -> Boolean): String {
        val raw = ws.raw(account)
        return listOf("EnMicroMsg.db", "EnMicroMsg.db-wal", "EnMicroMsg.db-shm").joinToString("") { name ->
            val f = File(raw, name)
            name + "=" + (if (f.isFile) sha256(f, cancelled) else "-") + ";"
        }
    }

    /** Shell helper printing the same fingerprint for the live files in directory $1. Plain text, `§` stands for `$`. */
    private val liveFingerprintFn: String = """
fp() {
  D="§1"
  out=""
  for F in EnMicroMsg.db EnMicroMsg.db-wal EnMicroMsg.db-shm; do
    if [ -f "§D/§F" ]; then out="§{out}§F=§(sha256sum "§D/§F" | cut -d' ' -f1);"; else out="§{out}§F=-;"; fi
  done
  echo "§out"
}
""".replace("§", "\$")

    /** Builds a verified offline install package (EnMicroMsg.db + install.sh) from the current draft. */
    fun createPackage(
        account: String,
        cancelled: () -> Boolean = { false },
        progress: (String, Long, Long) -> Unit = { _, _, _ -> },
    ): LiveWriteResult {
        guard(account, cancelled)
        val artifact = repo.exportEncryptedArtifact(account, cancelled, progress)
        guard(account, cancelled)
        val dir = File(ws.dir(account), "editing/live/${stamp()}-${UUID.randomUUID().toString().take(8)}")
            .apply { check(mkdirs() || isDirectory) }
        try {
            val target = File(dir, "EnMicroMsg.db")
            artifact.encrypted.inputStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        guard(account, cancelled)
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                    }
                    output.fd.sync()
                }
            }
            val sha = sha256(target, cancelled)
            check(sha == sha256(artifact.encrypted, cancelled)) { "安装包复制校验不一致，已停止" }
            // Pending sent pictures and videos travel with the package; install.sh copies media/ into the account folder.
            for ((rel, file) in repo.pendingMedia(account)) {
                guard(account, cancelled)
                File(dir, "media/$rel").apply { parentFile?.mkdirs() }.let { file.copyTo(it, overwrite = true) }
            }
            val remote = remoteDir(account)
            File(dir, "install.sh").writeText(offlineInstallScript(remote, sha, liveFingerprint(account, cancelled)))
            val manifest = buildJsonObject {
                put("status", "READY_OFFLINE")
                put("live_writeback", false)
                put("sha256", sha)
                put("revision", artifact.revision)
                put("messages", artifact.messages)
                put("remote_dir", remote)
                put("artifact", artifact.directory.name)
            }
            File(dir, "manifest.json").writeText(manifest.toString() + "\n")
            File(dir, "manifest.txt").writeText(
                "database=EnMicroMsg.db\ninstall=install.sh\nmode=whole-file-reencrypted\n" +
                    "usage=root: copy this folder to the device, then sh install.sh\n" +
                    "usage=import: replace EnMicroMsg.db inside the account folder of the import package\n")
            return LiveWriteResult(dir, sha, artifact.revision, artifact.messages, remote, "", false, true)
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    private fun dropDraft(account: String) {
        val dir = File(ws.dir(account), "editing")
        listOf("draft.db", "draft.db-journal", "draft.db-wal", "draft.db-shm").forEach { File(dir, it).delete() }
    }

    /** Installs the edited database into the live WeChat directory and refreshes the local snapshot. */
    fun install(
        account: String,
        cancelled: () -> Boolean = { false },
        progress: (String, Long, Long) -> Unit = { _, _, _ -> },
    ): LiveWriteResult {
        guard(account, cancelled)
        val meta = checkNotNull(ws.readMeta(account)) { "缺少这个账号的解密参数" }
        check(meta.source == Source.Root.name) { "这个账号不是通过 root 读取的，无法直接写入微信" }
        check(repo.hasUnrestoredEdits(account)) { "没有待写入的改动" }
        val identity = runCatching { hub.root.identity(account) }.getOrElse { error("无法通过 root 访问微信目录") }
        if (meta.accountHash.isNotBlank()) check(meta.accountHash == identity.accountHash) { "账号目录不一致，已停止" }
        if (meta.androidUserId != 0) check(meta.androidUserId == identity.androidUserId) { "安卓用户不一致，已停止" }
        check(identity.packageName == "com.tencent.mm")
        val pkg = createPackage(account, cancelled, progress)
        guard(account, cancelled)
        // Media files first: they are additive, and the database step below verifies its own result.
        for ((rel, file) in repo.pendingMedia(account)) {
            guard(account, cancelled)
            val remote = "${pkg.remoteDir}/$rel"
            hub.root.exec("mkdir -p ${q(remote.substringBeforeLast('/'))}")
            check(hub.root.push(file, remote)) { "推送媒体文件失败：$rel" }
            hub.root.exec("chown --reference=${q(pkg.remoteDir)} ${q(remote)} 2>/dev/null; restorecon ${q(remote)} 2>/dev/null; true")
        }
        val stamp = stamp()
        val staged = "${pkg.remoteDir}/EnMicroMsg.db.wedeep-$stamp.new"
        progress("PUSHING", 0, 1)
        check(hub.root.push(File(pkg.directory, "EnMicroMsg.db"), staged)) { "推送编辑后的数据库失败" }
        progress("INSTALLING", 0, 1)
        val (code, out) = hub.root.exec(
            directInstallScript(pkg.remoteDir, stamp, pkg.sha256, identity.androidUserId, liveFingerprint(account, cancelled)),
        )
        check(!out.contains("WEDEEP_LIVE_CHANGED")) {
            "微信数据库在读取快照之后发生了变化（可能收到了新消息），已取消写入。请重新读取该账号后再写回。"
        }
        check(code == 0 && out.contains("WEDEEP_INSTALLED")) { "写入微信失败：${out.take(300)}" }
        runCatching {
            val manifest = buildJsonObject {
                put("status", "INSTALLED")
                put("live_writeback", true)
                put("sha256", pkg.sha256)
                put("revision", pkg.revision)
                put("messages", pkg.messages)
                put("remote_dir", pkg.remoteDir)
                put("stamp", stamp)
                put("backup", "EnMicroMsg.db.wedeep-$stamp")
            }
            File(pkg.directory, "manifest.json").writeText(manifest.toString() + "\n")
        }
        // The live database now carries these edits. Drop the draft at once, so a failed refresh cannot
        // leave pending operations that would be written a second time.
        dropDraft(account)
        var refreshed = false
        try {
            progress("REFRESHING", 0, 1)
            val captured = SnapshotBackup(hub.root, ws).capture(account, cancelled) { phase, done, total ->
                progress(phase, done.toLong(), total.toLong())
            }
            check(captured) { "本地快照刷新失败" }
            val result = runBlocking { hub.service.prepare(account, force = true, cancelled = cancelled) }
            check(result is PrepareResult.Ready) { "本地解密刷新失败" }
            refreshed = true
        } catch (e: Exception) {
            if (cancelled() || e is java.util.concurrent.CancellationException) throw e
            // The live database is installed and verified; the local snapshot can be refreshed by re-reading the account.
        } finally {
            hub.invalidate()
        }
        return pkg.copy(stamp = stamp, refreshed = refreshed, offline = false)
    }

    /** Root script that installs the staged file with backup, verification and rollback. */
    private fun directInstallScript(dir: String, stamp: String, expectedSha: String, userId: Int, expectedLive: String): String {
        val sb = StringBuilder()
        sb.append("D=").append(q(dir)).append('\n')
        sb.append("STAMP=").append(q(stamp)).append('\n')
        sb.append("EXPECTED=").append(q(expectedSha)).append('\n')
        sb.append("am force-stop --user ").append(userId).append(" com.tencent.mm 2>/dev/null || am force-stop com.tencent.mm 2>/dev/null || true\n")
        sb.append("sleep 2\n")
        sb.append("if ps -A -o NAME= 2>/dev/null | grep -Eq '^com\\.tencent\\.mm(:|${'$'})'; then echo WEDEEP_STILL_RUNNING; exit 7; fi\n")
        sb.append("[ -f \"${'$'}D/EnMicroMsg.db\" ] || { echo WEDEEP_NO_LIVE_DB; exit 8; }\n")
        sb.append("OWNER=${'$'}(stat -c %u:%g \"${'$'}D/EnMicroMsg.db\")\n")
        sb.append("MODE=${'$'}(stat -c %a \"${'$'}D/EnMicroMsg.db\")\n")
        sb.append("STAGED=\"${'$'}D/EnMicroMsg.db.wedeep-${'$'}STAMP.new\"\n")
        sb.append("[ -f \"${'$'}STAGED\" ] || { echo WEDEEP_STAGE_MISSING; exit 8; }\n")
        sb.append("STAGED_SHA=${'$'}(sha256sum \"${'$'}STAGED\" | cut -d' ' -f1)\n")
        sb.append("[ \"${'$'}STAGED_SHA\" = \"${'$'}EXPECTED\" ] || { echo WEDEEP_STAGE_HASH_MISMATCH; rm -f \"${'$'}STAGED\"; exit 8; }\n")
        // Live files must still match the snapshot the edits were made on. Checked before any overwrite.
        sb.append(liveFingerprintFn)
        sb.append("EXPECTED_LIVE=").append(q(expectedLive)).append('\n')
        sb.append("LIVE_FP=\$(fp \"\$D\")\n")
        sb.append("[ \"\$LIVE_FP\" = \"\$EXPECTED_LIVE\" ] || { echo WEDEEP_LIVE_CHANGED; rm -f \"\$STAGED\"; exit 9; }\n")
        sb.append("for F in EnMicroMsg.db EnMicroMsg.db-wal EnMicroMsg.db-shm; do if [ -f \"${'$'}D/${'$'}F\" ]; then cp -af \"${'$'}D/${'$'}F\" \"${'$'}D/${'$'}F.wedeep-${'$'}STAMP\"; fi; done\n")
        sb.append("rollback() { echo WEDEEP_ROLLBACK; if [ -f \"${'$'}D/EnMicroMsg.db.wedeep-${'$'}STAMP\" ]; then cat \"${'$'}D/EnMicroMsg.db.wedeep-${'$'}STAMP\" > \"${'$'}D/EnMicroMsg.db\"; fi; if [ -f \"${'$'}D/EnMicroMsg.db-wal.wedeep-${'$'}STAMP\" ]; then cat \"${'$'}D/EnMicroMsg.db-wal.wedeep-${'$'}STAMP\" > \"${'$'}D/EnMicroMsg.db-wal\"; else rm -f \"${'$'}D/EnMicroMsg.db-wal\"; fi; if [ -f \"${'$'}D/EnMicroMsg.db-shm.wedeep-${'$'}STAMP\" ]; then cat \"${'$'}D/EnMicroMsg.db-shm.wedeep-${'$'}STAMP\" > \"${'$'}D/EnMicroMsg.db-shm\"; else rm -f \"${'$'}D/EnMicroMsg.db-shm\"; fi; rm -f \"${'$'}D/EnMicroMsg.db-journal\"; chown \"${'$'}OWNER\" \"${'$'}D/EnMicroMsg.db\" 2>/dev/null || true; chmod \"${'$'}MODE\" \"${'$'}D/EnMicroMsg.db\" 2>/dev/null || true; restorecon \"${'$'}D/EnMicroMsg.db\" >/dev/null 2>&1 || true; }\n")
        sb.append("OK=1\n")
        sb.append("cat \"${'$'}STAGED\" > \"${'$'}D/EnMicroMsg.db\" || OK=0\n")
        sb.append("if [ \"${'$'}OK\" = 1 ]; then rm -f \"${'$'}D/EnMicroMsg.db-wal\" \"${'$'}D/EnMicroMsg.db-shm\" \"${'$'}D/EnMicroMsg.db-journal\"; chown \"${'$'}OWNER\" \"${'$'}D/EnMicroMsg.db\" 2>/dev/null || true; chmod \"${'$'}MODE\" \"${'$'}D/EnMicroMsg.db\" 2>/dev/null || true; restorecon \"${'$'}D/EnMicroMsg.db\" >/dev/null 2>&1 || true; fi\n")
        sb.append("ACTUAL=\"\"\n")
        sb.append("if [ \"${'$'}OK\" = 1 ]; then ACTUAL=${'$'}(sha256sum \"${'$'}D/EnMicroMsg.db\" | cut -d' ' -f1); fi\n")
        sb.append("if [ \"${'$'}ACTUAL\" != \"${'$'}EXPECTED\" ]; then rollback; echo WEDEEP_FAILED; exit 10; fi\n")
        sb.append("rm -f \"${'$'}STAGED\"\n")
        sb.append("echo WEDEEP_INSTALLED\n")
        sb.append("echo \"backup=${'$'}D/EnMicroMsg.db.wedeep-${'$'}STAMP\"\n")
        return sb.toString()
    }

    /** Standalone root installer shipped in the folder next to the edited database, as in the reference build. */
    private fun offlineInstallScript(dir: String, sha: String, liveFp: String): String {
        val body = """
PKG=com.tencent.mm
NEW="§(dirname "§0")/EnMicroMsg.db"
echo "stopping §PKG"
am force-stop §PKG || true
sleep 2
echo "checking"
[ -f "§NEW" ]
[ "§(sha256sum "§NEW" | cut -d' ' -f1)" = "§EXPECTED" ]
#LIVE_GUARD
echo "backing up"
for F in "" -wal -shm; do
  if [ -f "§DIR/EnMicroMsg.db${'$'}F" ]; then cp -af "§DIR/EnMicroMsg.db${'$'}F" "§DIR/EnMicroMsg.db${'$'}F.wedeep-backup"; fi
done
rollback() {
  echo "rolling back"
  for F in "" -wal -shm; do
    if [ -f "§DIR/EnMicroMsg.db${'$'}F.wedeep-backup" ]; then cp -af "§DIR/EnMicroMsg.db${'$'}F.wedeep-backup" "§DIR/EnMicroMsg.db${'$'}F"; else rm -f "§DIR/EnMicroMsg.db${'$'}F"; fi
  done
}
trap 'RC=§?; if [ "§RC" -ne 0 ]; then rollback; echo "failed, backup restored"; fi' EXIT
echo "installing"
cat "§NEW" > "§DIR/EnMicroMsg.db"
rm -f "§DIR/EnMicroMsg.db-wal" "§DIR/EnMicroMsg.db-shm" "§DIR/EnMicroMsg.db-journal"
echo "labels"
chown §(stat -c %u:%g "§DIR") "§DIR/EnMicroMsg.db" 2>/dev/null || true
chmod 600 "§DIR/EnMicroMsg.db" 2>/dev/null || true
restorecon "§DIR/EnMicroMsg.db" 2>/dev/null || true
echo "media files"
MEDIA="§(dirname "§0")/media"
if [ -d "§MEDIA" ]; then
  OWNER=§(stat -c %u:%g "§DIR")
  for TOP in "§MEDIA"/*; do
    [ -d "§TOP" ] || continue
    NAME=§(basename "§TOP")
    mkdir -p "§DIR/§NAME"
    cp -rf "§TOP/." "§DIR/§NAME/"
    chown -R "§OWNER" "§DIR/§NAME" 2>/dev/null || true
    restorecon -R "§DIR/§NAME" 2>/dev/null || true
  done
fi
[ "§(sha256sum "§DIR/EnMicroMsg.db" | cut -d' ' -f1)" = "§EXPECTED" ]
echo done
""".replace("§", "\$").replace("#LIVE_GUARD\n", liveFingerprintFn +
            "EXPECTED_LIVE=" + q(liveFp) + "\n" +
            "LIVE_FP=\$(fp \"\$DIR\")\n" +
            "[ \"\$LIVE_FP\" = \"\$EXPECTED_LIVE\" ] || { echo WEDEEP_LIVE_CHANGED; exit 9; }\n")
        return "#!/system/bin/sh\n# WeDeep: install the edited WeChat database.\n# Run as root on the device: sh install.sh\n" +
            "set -e\nDIR=" + q(dir) + "\nEXPECTED=" + q(sha) + "\n" + body
    }
}
