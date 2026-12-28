package com.zeroui.template.wechat

import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** One message of a conversation file exported by WeDeep (`sessions/<talker>.json`). */
data class JsonSessionRow(
    val msgId: Long,
    val msgSvrId: Long,
    val type: Int,
    val isSend: Boolean,
    val createTime: Long,
    val talker: String,
    /** Stored form: group incoming messages carry the same `senderId:\n` prefix WeChat uses. */
    val content: String,
)

/** A parsed conversation. [contacts] maps synthetic sender ids of group members to their names. */
data class JsonSession(
    val talker: String,
    val title: String,
    val contacts: Map<String, String>,
    val rows: List<JsonSessionRow>,
)

private val SessionJson = Json { ignoreUnknownKeys = true }

/**
 * Sender id for a group member known only by name. It matches the sender-prefix pattern the
 * message parser recognises, so the group member name is shown instead of the group id.
 */
fun senderIdOf(name: String): String = "json_" + sha256Hex(name).take(12)

fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

/**
 * Parses a conversation file produced by WeDeep's JSON export. The `content` field of that
 * export is the rendered text (for example `[图片]`), so non-text messages keep only that label.
 */
fun parseSessionJson(text: String): JsonSession {
    val root = SessionJson.parseToJsonElement(text).jsonObject
    val talker = root.str("talker")
    require(talker.isNotBlank()) { "缺少会话标识（talker），不是 WeDeep 导出的会话文件" }
    val messages = root["messages"] as? JsonArray ?: error("缺少 messages 字段")
    val group = talker.endsWith("@chatroom")
    val contacts = LinkedHashMap<String, String>()
    val rows = messages.mapIndexed { index, element ->
        val m = element.jsonObject
        val isSend = m.str("isSend") == "true"
        val sender = m.str("sender").ifBlank { "对方" }
        val body = m.str("content")
        val raw = if (group && !isSend) {
            val senderId = senderIdOf(sender)
            contacts.putIfAbsent(senderId, sender)
            "$senderId:\n$body"
        } else {
            body
        }
        JsonSessionRow(
            msgId = m.str("msgId").toLongOrNull() ?: (index + 1).toLong(),
            msgSvrId = m.str("msgSvrId").toLongOrNull() ?: 0L,
            type = m.str("type").toIntOrNull() ?: 1,
            isSend = isSend,
            createTime = m.str("createTime").toLongOrNull() ?: 0L,
            talker = talker,
            content = raw,
        )
    }
    require(rows.isNotEmpty()) { "会话中没有消息" }
    return JsonSession(talker = talker, title = root.str("title"), contacts = contacts, rows = rows)
}

/**
 * Writes [session] into a fresh `plain.db` that [ChatDb] can read: a `message` table with the
 * columns the chat screens query, and an `rcontact` table for names. Without an `rconversation`
 * table the session list is built from `message`, so no extra table is needed.
 */
fun writeSessionDb(file: java.io.File, session: JsonSession) {
    file.delete()
    val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null)
    try {
        db.beginTransaction()
        db.execSQL("CREATE TABLE message (msgId INTEGER PRIMARY KEY, msgSvrId INTEGER, type INTEGER, isSend INTEGER, createTime INTEGER, talker TEXT, content TEXT, imgPath TEXT)")
        db.execSQL("CREATE TABLE rcontact (username TEXT PRIMARY KEY, conRemark TEXT, nickname TEXT)")
        val insertMessage = db.compileStatement("INSERT OR IGNORE INTO message VALUES (?, ?, ?, ?, ?, ?, ?, '')")
        for (row in session.rows) {
            insertMessage.clearBindings()
            insertMessage.bindLong(1, row.msgId)
            insertMessage.bindLong(2, row.msgSvrId)
            insertMessage.bindLong(3, row.type.toLong())
            insertMessage.bindLong(4, if (row.isSend) 1L else 0L)
            insertMessage.bindLong(5, row.createTime)
            insertMessage.bindString(6, row.talker)
            insertMessage.bindString(7, row.content)
            insertMessage.executeInsert()
        }
        val insertContact = db.compileStatement("INSERT OR IGNORE INTO rcontact VALUES (?, '', ?)")
        insertContact.bindString(1, session.talker)
        insertContact.bindString(2, session.title.ifBlank { session.talker })
        insertContact.executeInsert()
        for ((id, name) in session.contacts) {
            insertContact.clearBindings()
            insertContact.bindString(1, id)
            insertContact.bindString(2, name)
            insertContact.executeInsert()
        }
        db.setTransactionSuccessful()
    } finally {
        if (db.inTransaction()) db.endTransaction()
        db.close()
    }
}
