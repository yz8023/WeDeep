package com.zeroui.template.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JsonSessionTest {
    private val single = """
        {"title":"小明","talker":"wxid_xm","messages":[
        {"msgId":1,"msgSvrId":11,"type":1,"isSend":false,"createTime":1700000000000,"sender":"小明","kind":"Text","content":"你好","mediaPath":null},
        {"msgId":2,"msgSvrId":12,"type":1,"isSend":true,"createTime":1700000060000,"sender":"我","kind":"Text","content":"在吗\n看到了","mediaPath":null},
        {"msgId":3,"msgSvrId":13,"type":3,"isSend":false,"createTime":1700000120000,"sender":"小明","kind":"Image","content":"[图片]","mediaPath":null}
        ]}
    """.trimIndent()

    private val group = """
        {"title":"周末群","talker":"123@chatroom","messages":[
        {"msgId":5,"msgSvrId":50,"type":1,"isSend":false,"createTime":1700000000000,"sender":"张三","kind":"Text","content":"大家好","mediaPath":null},
        {"msgId":6,"msgSvrId":60,"type":1,"isSend":true,"createTime":1700000010000,"sender":"我","kind":"Text","content":"好","mediaPath":null},
        {"msgId":7,"msgSvrId":70,"type":1,"isSend":false,"createTime":1700000020000,"sender":"张三","kind":"Text","content":"收到","mediaPath":null}
        ]}
    """.trimIndent()

    @Test
    fun parsesSingleChatRows() {
        val s = parseSessionJson(single)
        assertEquals("wxid_xm", s.talker)
        assertEquals("小明", s.title)
        assertEquals(3, s.rows.size)
        assertEquals("你好", s.rows[0].content)
        assertFalse(s.rows[0].isSend)
        assertTrue(s.rows[1].isSend)
        assertEquals("在吗\n看到了", s.rows[1].content)
        assertEquals(3, s.rows[2].type)
        assertEquals("[图片]", s.rows[2].content)
        assertEquals(1700000060000L, s.rows[1].createTime)
        assertTrue(s.contacts.isEmpty())
    }

    @Test
    fun groupIncomingGetsSenderPrefixAndContact() {
        val s = parseSessionJson(group)
        val id = senderIdOf("张三")
        assertEquals(mapOf(id to "张三"), s.contacts)
        assertEquals("$id:\n大家好", s.rows[0].content)
        assertEquals("好", s.rows[1].content)
        assertEquals("$id:\n收到", s.rows[2].content)
    }

    @Test
    fun senderIdMatchesParserPattern() {
        val pattern = Regex("^([A-Za-z0-9_\\-@.]{2,64}):\\r?\\n")
        val id = senderIdOf("某某 with spaces")
        assertTrue(pattern.containsMatchIn("$id:\nhi"))
        assertEquals(senderIdOf("张三"), senderIdOf("张三"))
    }

    @Test
    fun rejectsFileWithoutTalker() {
        try {
            parseSessionJson("""{"title":"x","messages":[]}""")
            fail("expected failure")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("talker"))
        }
    }

    @Test
    fun rejectsEmptyConversation() {
        try {
            parseSessionJson("""{"title":"x","talker":"wxid_a","messages":[]}""")
            fail("expected failure")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("没有消息"))
        }
    }

    @Test
    fun detectsJsonHeadWithBom() {
        val bytes = "\uFEFF  {\"a\":1}".toByteArray(Charsets.UTF_8)
        assertTrue(isSessionJsonHead(bytes, bytes.size))
        val zip = byteArrayOf(80, 75, 3, 4)
        assertFalse(isSessionJsonHead(zip, zip.size))
    }
}
