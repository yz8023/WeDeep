package app.wedeep.core

import app.wedeep.core.export.ExportMessage
import app.wedeep.core.export.ExportWriter
import app.wedeep.core.export.XlsxStreamWriter
import app.wedeep.core.model.Kind
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XlsxStreamTest {
    @Test fun streamedWorkbookIsWellFormedAndKeepsCellValues() {
        val out = ByteArrayOutputStream()
        XlsxStreamWriter(out).use { w ->
            w.row(listOf("时间", "内容"))
            w.row(listOf("a&b <c>", "=SUM(1,2)"))
            w.row(listOf("_x0041_", "x\u0001y"))
        }
        var sheet = ""
        var names = mutableListOf<String>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val bytes = zip.readBytes()
                names += e.name
                DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(bytes.inputStream())
                if (e.name == "xl/worksheets/sheet1.xml") sheet = bytes.toString(Charsets.UTF_8)
            }
        }
        assertTrue(names.containsAll(listOf("[Content_Types].xml", "xl/workbook.xml", "xl/worksheets/sheet1.xml")))
        assertFalse(sheet.contains("<f>"))
        assertTrue(sheet.contains("a&amp;b &lt;c&gt;"))
        assertTrue(sheet.contains("_x005F_x0041_"))
        assertTrue(sheet.contains("x_x0001_y"))
        assertEquals(3, Regex("<row ").findAll(sheet).count())
        assertTrue(sheet.contains("r=\"B2\""))
    }

    @Test fun columnNamesRollOverAfterZ() {
        assertEquals("A", XlsxStreamWriter.columnName(0))
        assertEquals("Z", XlsxStreamWriter.columnName(25))
        assertEquals("AA", XlsxStreamWriter.columnName(26))
    }

    @Test fun txtLineHasOneMessagePerLine() {
        val sb = StringBuilder()
        ExportWriter.txtMessage(sb, ExportMessage(1, 1, 1, true, 1_700_000_000_000L, "", Kind.Text, "多行\n内容"))
        ExportWriter.txtMessage(sb, ExportMessage(2, 2, 3, false, 1_700_000_001_000L, "张三", Kind.Image, "[图片]", "../media/2.jpg"))
        val lines = sb.toString().trimEnd('\n').split('\n')
        assertEquals("two messages, embedded newline must not add a line", 2, lines.size)
        assertTrue(lines[0].endsWith(": 多行 内容"))
        assertTrue(lines[1].contains("张三: [图片] [../media/2.jpg]"))
    }
}
