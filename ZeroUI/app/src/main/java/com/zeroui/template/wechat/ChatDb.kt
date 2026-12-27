package com.zeroui.template.wechat

import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import app.wedeep.core.model.DisplayNames
import app.wedeep.core.model.Content
import app.wedeep.core.model.Kind
import app.wedeep.core.model.MessageParser
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Row of the conversation list. */
data class Session(
    val talker: String,
    val title: String,
    val summary: String,
    val time: Long,
    val unread: Int,
) {
    val isGroup: Boolean get() = talker.endsWith("@chatroom")
}

/** One message ready to render. */
data class ChatMessage(
    val msgId: Long,
    val svrId: Long,
    val type: Int,
    val isSend: Boolean,
    val time: Long,
    val talker: String,
    val senderId: String?,
    val senderName: String,
    val content: Content,
    val mediaName: String?,
    /** Exact stored message.content, including any group sender prefix. */
    val rawContent: String = "",
)

/**
 * One entry of the address book; [members] is the member count of a group, 0 when unknown.
 * [strangerMark] is true when the stored profile carries a stranger ticket.
 */
data class Contact(
    val username: String,
    val name: String,
    val nickname: String,
    val remark: String,
    val alias: String,
    val isGroup: Boolean,
    val members: Int = 0,
    val strangerMark: Boolean = false,
    val gender: String = "",
    val region: String = "",
    val signature: String = "",
)

/** Profile fields of an rcontact row; a missing column yields an empty value. */
private fun profileSelect(cols: Set<String>): String {
    fun text(name: String) = if (name in cols) name else "''"
    return ", ${text("sex")} AS sex, ${text("province")} AS province, ${text("city")} AS city, ${text("signature")} AS signature"
}

private fun genderLabel(sex: Long): String = when (sex) { 1L -> "男"; 2L -> "女"; else -> "" }
private fun regionLabel(province: String, city: String): String = listOf(province, city).filter { it.isNotBlank() }.joinToString(" ")

/** Ticket WeChat stores for a profile seen as a stranger, such as `v3_xxx@stranger`. */
private val StrangerTicket = Regex("""[A-Za-z0-9_\-]{8,}@stranger""")

/** True when [text] or the strings inside [blob] contain a stranger ticket. */
private fun hasStrangerTicket(text: String, blob: ByteArray?): Boolean {
    if (StrangerTicket.containsMatchIn(text)) return true
    if (blob == null || blob.isEmpty()) return false
    return StrangerTicket.containsMatchIn(String(blob, Charsets.ISO_8859_1))
}

/** How a friend has cut the account off; [Suspected] rests on a profile mark only. */
enum class Severance { Deleted, Blocked, Suspected }

/** A friend whose latest system notice shows [kind], seen at [time]. */
data class SeveredFriend(val username: String, val kind: Severance, val time: Long)

/** System notice fragments WeChat shows when a message cannot reach a friend. */
private val DeletedNotices = listOf("开启了朋友验证", "你还不是他（她）朋友", "Friend Confirmation", "not his/her friend")
private val BlockedNotices = listOf("被对方拒收", "rejected by the receiver", "rejected by the recipient")

/** A message found by search. */

/** Built-in WeChat entries that are stored as contacts but are not people. */
private val SystemContacts = setOf(
    "filehelper", "weixin", "fmessage", "medianote", "floatbottle", "qmessage", "qqmail", "tmessage",
    "qqsync", "qqfriend", "weibo", "newsapp", "blogapp", "facebookapp", "masssendapp", "feedsapp",
    "voipapp", "officialaccounts", "voicevoipapp", "voiceinputapp", "linkedinplugin", "notifymessage",
    "appbrandcustomerservicemsg", "pc_share", "notification_messages", "helper_entry",
)

data class SearchHit(val msgId: Long, val talker: String, val title: String, val text: String, val time: Long)

/** Media entry of a conversation. */
data class ImageReferences(val big: String,val medium: String,val hevc: String,val thumb: String)

data class MediaItem(val msgId: Long, val type: Int, val mediaName: String?, val time: Long)

/**
 * Read-only access to a decrypted account database.
 * [close] waits for running queries; after it, every query reads as empty.
 */
class ChatDb(plain: File) : Closeable {
    private val db: SQLiteDatabase = SQLiteDatabase.openDatabase(plain.path, null, SQLiteDatabase.OPEN_READONLY)
    private val lock = ReentrantReadWriteLock()
    @Volatile private var closed = false
    private val names = ConcurrentHashMap<String, String>()
    internal val tables: Set<String> = queryStrings("SELECT name FROM sqlite_master WHERE type='table'").toSet()

    /** Runs [sql] and hands the cursor to [block] while the database is held open. */
    internal inline fun <T> query(sql: String, args: Array<String>?, block: (Cursor) -> T): T = lock.read {
        val cursor = if (closed) MatrixCursor(emptyArray()) else db.rawQuery(sql, args)
        cursor.use(block)
    }

    internal fun columns(table: String): Set<String> =
        query("PRAGMA table_info($table)", null) { c ->
            buildSet { while (c.moveToNext()) add(c.getString(1)) }
        }

    private fun queryStrings(sql: String): List<String> =
        query(sql, null) { c -> buildList { while (c.moveToNext()) add(c.getString(0).orEmpty()) } }

    private val messageColumns by lazy { columns("message") }

    private fun Cursor.str(name: String): String = getColumnIndex(name).let { if (it >= 0) getString(it).orEmpty() else "" }
    private fun Cursor.lng(name: String): Long = getColumnIndex(name).let { if (it >= 0) getLong(it) else 0L }

    /** Display name of a contact: remark, then nickname, then the id. */
    fun displayName(username: String): String = names.getOrPut(username) {
        if ("rcontact" !in tables) return@getOrPut username
        query("SELECT conRemark, nickname FROM rcontact WHERE username = ?", arrayOf(username)) { c ->
            if (c.moveToFirst()) DisplayNames.preferred(c.getString(0).orEmpty(), c.getString(1).orEmpty(), username) else username
        }
    }

    /**
     * Friends and saved groups of the account, without official accounts, system entries,
     * deleted contacts and [self].
     */
    fun contacts(self: String?): List<Contact> {
        if ("rcontact" !in tables) return emptyList()
        val cols = columns("rcontact")
        fun text(name: String) = if (name in cols) name else "''"
        fun number(name: String) = if (name in cols) name else "0"
        val sql = "SELECT username, ${text("alias")} AS alias, ${text("conRemark")} AS conRemark, ${text("nickname")} AS nickname, " +
            "${number("type")} AS type, ${number("verifyFlag")} AS verifyFlag, ${number("deleteFlag")} AS deleteFlag, " +
            "${text("encryptUsername")} AS encryptUsername, ${if ("lvbuff" in cols) "lvbuff" else "NULL"} AS lvbuff" +
            "${profileSelect(cols)} FROM rcontact"
        val counts = memberCounts()
        return query(sql, null) { c ->
            buildList {
                while (c.moveToNext()) {
                    val username = c.str("username")
                    val type = c.lng("type")
                    if (username.isBlank() || username == self || username in SystemContacts) continue
                    if (username.startsWith("gh_") || c.lng("verifyFlag") != 0L || c.lng("deleteFlag") != 0L) continue
                    if (!username.endsWith("@chatroom") && type and 1L == 0L) continue
                    val remark = c.str("conRemark")
                    val nickname = c.str("nickname")
                    val group = username.endsWith("@chatroom")
                    val blobAt = c.getColumnIndex("lvbuff")
                    val blob = if (blobAt >= 0 && c.getType(blobAt) == Cursor.FIELD_TYPE_BLOB) c.getBlob(blobAt) else null
                    add(
                        Contact(
                            username = username,
                            name = DisplayNames.preferred(remark, nickname, username),
                            nickname = nickname,
                            remark = remark,
                            alias = c.str("alias"),
                            isGroup = group,
                            members = counts[username] ?: 0,
                            strangerMark = !group && hasStrangerTicket(c.str("encryptUsername"), blob),
                            gender = genderLabel(c.lng("sex")),
                            region = regionLabel(c.str("province"), c.str("city")),
                            signature = c.str("signature"),
                        ),
                    )
                }
            }
        }
    }

    /** Member count of every group the `chatroom` table knows. */
    private fun memberCounts(): Map<String, Int> {
        if ("chatroom" !in tables) return emptyMap()
        val cols = columns("chatroom")
        val key = listOf("chatroomname", "username").firstOrNull { it in cols } ?: return emptyMap()
        if ("memberlist" !in cols) return emptyMap()
        return query("SELECT $key, memberlist FROM chatroom", null) { c ->
            buildMap {
                while (c.moveToNext()) {
                    val room = c.getString(0).orEmpty()
                    val list = c.getString(1).orEmpty()
                    if (room.isNotBlank()) put(room, list.split(';').count { it.isNotBlank() })
                }
            }
        }
    }

    /**
     * Friends whose latest delivery notice says they deleted or blocked the account,
     * unless they wrote again after that notice.
     */
    fun severedFriends(): List<SeveredFriend> {
        if ("message" !in tables) return emptyList()
        val patterns = (DeletedNotices + BlockedNotices).joinToString(" OR ") { "content LIKE ?" }
        val args = (DeletedNotices + BlockedNotices).map { "%$it%" }.toTypedArray()
        val latest = HashMap<String, SeveredFriend>()
        query(
            "SELECT talker, content, createTime FROM message WHERE (type & 65535) = 10000 AND talker NOT LIKE '%@chatroom' AND ($patterns) ORDER BY createTime",
            args,
        ) { c ->
            while (c.moveToNext()) {
                val talker = c.getString(0).orEmpty()
                val content = c.getString(1).orEmpty()
                val kind = if (BlockedNotices.any { content.contains(it, ignoreCase = true) }) Severance.Blocked else Severance.Deleted
                if (talker.isNotBlank()) latest[talker] = SeveredFriend(talker, kind, c.getLong(2))
            }
        }
        if (latest.isEmpty()) return emptyList()
        val lastHeard = HashMap<String, Long>()
        query("SELECT talker, MAX(createTime) FROM message WHERE isSend = 0 AND (type & 65535) != 10000 GROUP BY talker", null) { c ->
            while (c.moveToNext()) lastHeard[c.getString(0).orEmpty()] = c.getLong(1)
        }
        return latest.values.filter { (lastHeard[it.username] ?: 0L) < it.time }.sortedByDescending { it.time }
    }

    private fun titleOf(talker: String): String {
        val name = displayName(talker)
        return if (name == talker && talker.endsWith("@chatroom")) "群聊" else name
    }

    /** Conversation preview: the stored digest for text, a type label otherwise; `%s` is the sender. */
    private fun summaryOf(type: Int, content: String, digest: String, digestUser: String): String {
        val family = MessageParser.family(type)
        val text = if (family == 1 || family == 10000 || family == 10002) {
            digest.ifBlank { MessageParser.summary(type, content) }
        } else {
            MessageParser.summary(type, content).takeIf { !it.startsWith("[暂不支持") } ?: digest
        }
        if (!text.contains("%s")) return text
        val sender = digestUser.takeIf { it.isNotBlank() }?.let { displayName(it) }
        return if (sender == null) text.replace("%s:", "").replace("%s", "").trim() else text.replace("%s", sender)
    }

    fun sessions(limit: Int = 100_000): List<Session> {
        if ("rconversation" in tables) {
            val cols = columns("rconversation")
            val timeCol = listOf("conversationTime", "time").firstOrNull { it in cols } ?: "rowid"
            val digest = if ("digest" in cols) "digest" else "''"
            val content = if ("content" in cols) "content" else "''"
            val msgType = if ("msgType" in cols) "msgType" else "1"
            val unread = if ("unReadCount" in cols) "unReadCount" else "0"
            val digestUser = if ("digestUser" in cols) "digestUser" else "''"
            val sql = "SELECT username, $unread AS u, $msgType AS t, $content AS c, $digest AS d, $timeCol AS tm, $digestUser AS du " +
                "FROM rconversation ORDER BY tm DESC LIMIT $limit"
            val out = ArrayList<Session>()
            query(sql, null) { c ->
                while (c.moveToNext()) {
                    val talker = c.getString(0).orEmpty()
                    if (talker.isBlank()) continue
                    val type = c.getString(2)?.toIntOrNull() ?: 1
                    val summary = summaryOf(type, c.getString(3).orEmpty(), c.getString(4).orEmpty(), c.getString(6).orEmpty())
                    out += Session(talker, titleOf(talker), summary, c.getLong(5), c.getInt(1))
                }
            }
            if (out.isNotEmpty()) return out
        }
        val out = ArrayList<Session>()
        query(
            "SELECT talker, MAX(createTime) AS tm, COUNT(*) FROM message GROUP BY talker ORDER BY tm DESC LIMIT $limit",
            null,
        ) { c ->
            while (c.moveToNext()) {
                val talker = c.getString(0).orEmpty()
                out += Session(talker, titleOf(talker), "", c.getLong(1), 0)
            }
        }
        return out
    }

    internal fun readMessage(c: Cursor): ChatMessage {
        val talker = c.str("talker")
        val type = c.getInt(c.getColumnIndexOrThrow("type"))
        val isSend = c.lng("isSend") == 1L
        val raw = c.str("content")
        val isGroup = talker.endsWith("@chatroom")
        val split = if (isGroup && !isSend) MessageParser.splitSender(raw) else null
        val body = split?.body ?: raw
        val senderId = if (isSend) null else split?.sender ?: talker.takeIf { !isGroup }
        val senderName = when {
            isSend -> "我"
            senderId != null -> displayName(senderId)
            else -> talker
        }
        return ChatMessage(
            msgId = c.lng("msgId"),
            svrId = c.lng("msgSvrId"),
            type = type,
            isSend = isSend,
            time = c.lng("createTime"),
            talker = talker,
            senderId = senderId,
            senderName = senderName,
            content = MessageParser.parse(type, body),
            mediaName = c.str("imgPath").ifBlank { null },
            rawContent = raw,
        )
    }

    internal val select = "SELECT msgId, msgSvrId, type, isSend, createTime, talker, content, imgPath FROM message"

    private fun pivot(talker: String, id: Long): Long? =
        query("SELECT createTime FROM message WHERE talker=? AND msgId=?", arrayOf(talker,id.toString())) {
            if (it.moveToFirst()) it.getLong(0) else null
        }

    /** Stable chronological pagination: duplicate dates use msgId as a tie-breaker. */
    fun older(talker: String, beforeMsgId: Long?, limit: Int = 50): List<ChatMessage> {
        require(limit in 1..100000)
        val time = beforeMsgId?.let { pivot(talker,it) ?: return emptyList() }
        val clause = if (time != null) "AND (createTime < ? OR (createTime = ? AND msgId < ?))" else ""
        val args = if(time != null) arrayOf(talker,time.toString(),time.toString(),beforeMsgId.toString()) else arrayOf(talker)
        return query("$select WHERE talker=? $clause ORDER BY createTime DESC,msgId DESC LIMIT $limit",args) { c ->
            buildList { while(c.moveToNext()) add(readMessage(c)) }
        }.reversed()
    }

    fun newer(talker: String, afterMsgId: Long, limit: Int = 50): List<ChatMessage> {
        require(limit in 1..100000)
        val time = pivot(talker,afterMsgId) ?: return emptyList()
        return query("$select WHERE talker=? AND (createTime > ? OR (createTime = ? AND msgId > ?)) ORDER BY createTime,msgId LIMIT $limit",
            arrayOf(talker,time.toString(),time.toString(),afterMsgId.toString())) { c ->
            buildList { while(c.moveToNext()) add(readMessage(c)) }
        }
    }

    fun window(talker: String, msgId: Long, before: Int = 20, after: Int = 60): List<ChatMessage> {
        require(before > 0 && after > 0)
        val exact = query("$select WHERE talker=? AND msgId=?", arrayOf(talker,msgId.toString())) { c ->
            if(c.moveToFirst()) readMessage(c) else null
        } ?: return emptyList()
        return older(talker,msgId,before) + exact + newer(talker,msgId,after)
    }

    /** First message at or after the selected local-time instant. */
    fun firstAtOrAfter(talker: String, instantMs: Long): Long? =
        query("SELECT msgId FROM message WHERE talker=? AND createTime>=? ORDER BY createTime,msgId LIMIT 1", arrayOf(talker,instantMs.toString())) {
            if(it.moveToFirst()) it.getLong(0) else null
        }

    /** IDs only: exact count without loading every raw card into UI memory. */
    fun searchMessageIds(talker: String, keyword: String): List<Long> {
        if(keyword.isBlank()) return emptyList()
        val escaped = keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        return query("SELECT msgId FROM message WHERE talker=? AND content LIKE ? ESCAPE '\\' ORDER BY createTime,msgId", arrayOf(talker,"%$escaped%")) {
            buildList { while(it.moveToNext()) add(it.getLong(0)) }
        }
    }

    fun search(keyword: String, limit: Int = 200, talker: String? = null): List<SearchHit> {
        if (keyword.isBlank()) return emptyList()
        val escaped = keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val scope = if (talker != null) "AND talker = ?" else ""
        val args = buildList { add("%$escaped%"); if (talker != null) add(talker) }.toTypedArray()
        return query(
            "$select WHERE content LIKE ? ESCAPE '\\' AND (type = 1 OR (type & 65535) = 49) $scope ORDER BY createTime DESC,msgId DESC LIMIT $limit",
            args,
        ) { c ->
            buildList {
                while (c.moveToNext()) {
                    val m = readMessage(c)
                    add(SearchHit(m.msgId, m.talker, titleOf(m.talker), m.content.text, m.time))
                }
            }
        }
    }

    /** Image indices belong to this database/account; svrId is preferred over stale local IDs. */
    fun imageReferences(msgId: Long): ImageReferences? {
        if("ImgInfo2" !in tables) return null
        val message = query("SELECT msgSvrId,talker FROM message WHERE msgId=?",arrayOf(msgId.toString())) {
            if(it.moveToFirst()) it.getLong(0) to it.getString(1).orEmpty() else null
        } ?: return null
        val cols = columns("ImgInfo2")
        val names = listOf("bigImgPath","midImgPath","hevcPath","thumbImgPath")
        val projection = names.joinToString(",") { if(it in cols) it else "''" }
        fun find(column: String,key: Long): ImageReferences? {
            if(column !in cols || key == 0L) return null
            val scoped = if("msgTalker" in cols) "AND (msgTalker=? OR msgTalker IS NULL OR msgTalker='')" else ""
            val args = if("msgTalker" in cols) arrayOf(key.toString(),message.second) else arrayOf(key.toString())
            return query("SELECT $projection FROM ImgInfo2 WHERE $column=? $scoped ORDER BY id DESC LIMIT 1",args) {
                if(it.moveToFirst()) ImageReferences(it.getString(0).orEmpty(),it.getString(1).orEmpty(),it.getString(2).orEmpty(),it.getString(3).orEmpty()) else null
            }
        }
        return find("msgSvrId",message.first) ?: find("msglocalid",msgId)
    }

    fun media(talker: String, limit: Int = 300, beforeMsgId: Long? = null): List<MediaItem> {
        val cursor = if (beforeMsgId != null) "AND msgId < $beforeMsgId" else ""
        return query(
            "SELECT msgId, type, imgPath, createTime FROM message WHERE talker = ? AND type IN (3, 43, 62) $cursor ORDER BY msgId DESC LIMIT $limit",
            arrayOf(talker),
        ) { c ->
            buildList { while (c.moveToNext()) add(MediaItem(c.getLong(0), c.getInt(1), c.getString(2), c.getLong(3))) }
        }
    }

    /** Export traversal uses msgId independently of chronological UI pagination. */
    fun forEachMessage(talker: String, afterMsgId: Long = 0, block: (ChatMessage) -> Unit) {
        var last = afterMsgId
        while (true) {
            val batch = query("$select WHERE talker=? AND msgId>? ORDER BY msgId LIMIT 500",arrayOf(talker,last.toString())) { c ->
                buildList { while(c.moveToNext()) add(readMessage(c)) }
            }
            if(batch.isEmpty()) break
            batch.forEach(block)
            last = batch.last().msgId
        }
    }

    fun countMessages(talker: String): Long =
        query("SELECT COUNT(*) FROM message WHERE talker = ?", arrayOf(talker)) { if (it.moveToFirst()) it.getLong(0) else 0L }


    /** True when the schema has the columns the reader needs. */
    fun isCompatible(): Boolean = "message" in tables && listOf("msgId", "type", "createTime", "talker", "content").all { it in messageColumns }

    override fun close() = lock.write {
        if (!closed) {
            closed = true
            db.close()
        }
    }
}


/** Content categories offered by the chat search, mirroring WeChat's filter chips. */
enum class ChatCategory(val label: String) {
    Link("链接"), Image("图片"), Voice("语音"), Video("视频"), File("文件"),
    RedPacket("红包"), MiniProgram("小程序"), LocationCard("位置名片"), Transfer("转账"),
}

/** True when a parsed message kind belongs to the category. */
fun ChatCategory.matches(kind: Kind): Boolean = when (this) {
    ChatCategory.Link -> kind == Kind.Link
    ChatCategory.Image -> kind == Kind.Image
    ChatCategory.Voice -> kind == Kind.Voice
    ChatCategory.Video -> kind == Kind.Video
    ChatCategory.File -> kind == Kind.File
    ChatCategory.RedPacket -> kind == Kind.RedPacket
    ChatCategory.MiniProgram -> kind == Kind.MiniProgram
    ChatCategory.LocationCard -> kind == Kind.Location || kind == Kind.Card
    ChatCategory.Transfer -> kind == Kind.Transfer
}

private val CategoryFamilies: Map<ChatCategory, List<Int>> = mapOf(
    ChatCategory.Link to listOf(49),
    ChatCategory.Image to listOf(3),
    ChatCategory.Voice to listOf(34),
    ChatCategory.Video to listOf(43, 62),
    ChatCategory.File to listOf(49),
    ChatCategory.RedPacket to listOf(49),
    ChatCategory.MiniProgram to listOf(49),
    ChatCategory.LocationCard to listOf(48, 42),
    ChatCategory.Transfer to listOf(49),
)

private fun escapeLike(text: String): String =
    text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

/** A member of a group chat, resolved through the address book when possible. */
data class GroupMember(
    val username: String,
    val name: String,
    val nickname: String,
    val remark: String,
    val gender: String = "",
    val region: String = "",
    val signature: String = "",
)

/**
 * Keyword plus category search of one conversation.
 * Categories prefilter on the stored type family; app messages (type 49) are then
 * checked against the parsed kind because their subtype lives inside the body.
 */
fun ChatDb.searchMessages(
    talker: String,
    keyword: String,
    categories: Set<ChatCategory> = emptySet(),
    limit: Int = 500,
): List<ChatMessage> {
    require(limit in 1..5000)
    val families = categories.flatMap { CategoryFamilies[it].orEmpty() }.distinct()
    val typeClause = if (families.isEmpty()) "" else "AND (type & 65535) IN (${families.joinToString(",")})"
    val likeClause = if (keyword.isBlank()) "" else "AND content LIKE ? ESCAPE '\\'"
    val args = buildList {
        add(talker)
        if (keyword.isNotBlank()) add("%${escapeLike(keyword)}%")
    }.toTypedArray()
    return query(
        "$select WHERE talker=? $typeClause $likeClause ORDER BY createTime DESC, msgId DESC LIMIT $limit",
        args,
    ) { c ->
        buildList {
            while (c.moveToNext()) {
                val m = readMessage(c)
                if (categories.isEmpty() || categories.any { it.matches(m.content.kind) }) add(m)
            }
        }
    }
}

/** One message by id, or null when it does not belong to [talker]. */
fun ChatDb.message(talker: String, msgId: Long): ChatMessage? =
    query("$select WHERE talker=? AND msgId=?", arrayOf(talker, msgId.toString())) { c ->
        if (c.moveToFirst()) readMessage(c) else null
    }

/** Members of a group chat, in the order WeChat stores them. */
fun ChatDb.groupMembers(talker: String): List<GroupMember> {
    if (!talker.endsWith("@chatroom") || "chatroom" !in tables) return emptyList()
    val cols = columns("chatroom")
    val key = listOf("chatroomname", "username").firstOrNull { it in cols } ?: return emptyList()
    if ("memberlist" !in cols) return emptyList()
    val list = query("SELECT memberlist FROM chatroom WHERE $key=?", arrayOf(talker)) { c ->
        if (c.moveToFirst()) c.getString(0).orEmpty() else ""
    }
    val profiles = HashMap<String, GroupMember>()
    if ("rcontact" in tables) {
        val rc = columns("rcontact")
        query("SELECT username, nickname, conRemark${profileSelect(rc)} FROM rcontact", null) { c ->
            while (c.moveToNext()) {
                val nickname = c.getString(1).orEmpty()
                val remark = c.getString(2).orEmpty()
                profiles[c.getString(0)] = GroupMember(
                    username = c.getString(0),
                    name = DisplayNames.preferred(remark, nickname, c.getString(0)),
                    nickname = nickname,
                    remark = remark,
                    gender = genderLabel(c.getLong(3)),
                    region = regionLabel(c.getString(4).orEmpty(), c.getString(5).orEmpty()),
                    signature = c.getString(6).orEmpty(),
                )
            }
        }
    }
    return list.split(';').map { it.trim() }.filter { it.isNotBlank() }.map { username ->
        profiles[username] ?: GroupMember(username, username, "", "")
    }
}
