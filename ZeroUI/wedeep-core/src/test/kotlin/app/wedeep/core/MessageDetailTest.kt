package app.wedeep.core

import app.wedeep.core.model.*
import org.junit.Assert.*
import org.junit.Test

class MessageDetailTest {
    @Test fun everyKindRetainsExactBody() {
        for(type in listOf(1,3,34,43,47,48,42,50,10000,10002,49,9876)) {
            val raw = "  <msg>\r\n<x>&amp; &#x20; <![CDATA[原文]]></x></msg> \n"
            assertEquals(raw,MessageParser.parse(type,raw).raw)
        }
    }
    @Test fun musicAndUnknownCardsHaveUsefulFields() {
        val raw = "<msg><appmsg appid='fixture'><title><![CDATA[A &amp; B]]></title><type>3</type><des>歌手 &amp; 曲名</des><url>https://fixture.invalid/?a=1&amp;b=2</url></appmsg></msg>"
        val music = MessageParser.parse(49,raw)
        assertEquals("A &amp; B",music.title)
        assertEquals("歌手 & 曲名",music.detail)
        assertEquals("https://fixture.invalid/?a=1&b=2",music.url)
        assertTrue(music.text.startsWith("[音乐]"))
        assertEquals(raw,music.raw)
        val unknown = MessageParser.parse(49,"<msg><appmsg><type>9001</type><des>已保留</des></appmsg></msg>")
        assertEquals(Kind.Unknown,unknown.kind)
        assertEquals("[卡片类型 9001]",unknown.text)
        assertEquals("已保留",unknown.detail)
    }
    @Test fun quoteScopeAndSingleQuotedAttributes() {
        val raw = "<msg><appmsg><title>正文</title><type>57</type><refermsg><type>1</type><displayname>昵称</displayname><content><![CDATA[&amp; <literal>]]></content></refermsg></appmsg></msg>"
        val quote = MessageParser.parse(49,raw)
        assertEquals(Kind.Quote,quote.kind)
        assertEquals("昵称: &amp; <literal>",quote.detail)
        assertEquals("&lt;",Xml.text("<x>&amp;lt;</x>","x"))
        assertEquals("A & B",Xml.attr("<msg nickname='A &amp; B'/>","msg","nickname"))
        assertEquals("&#xD800;",Xml.unescape("&#xD800;"))
    }
}
