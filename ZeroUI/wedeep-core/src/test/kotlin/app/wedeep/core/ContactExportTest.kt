package app.wedeep.core
import app.wedeep.core.contacts.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class ContactExportTest {
    private val rows = listOf(
        ContactRecord("000123456789012345678901234567890", "\u200b🧑🏽\u200d💻", "=SUM(1,2)", "+123", addedAt="", realNameSuffix="**宇"),
        ContactRecord("room@chatroom", "A&B <'\"\n", "a\u0001b", "_x0041_", true),
        ContactRecord("wxid_empty", "x".repeat(8000), "", "")
    )
    private val options = ContactExportOptions(ContactField.entries.reversed(), true)
    @Test fun fourFormatsProduceParsableFilesAndPreserveOrder() {
        val target = System.getenv("WEDEEP_TEST_ROOT")?.let { File(it,"work/export-fixtures").apply { mkdirs() } }
        for (format in ContactFormat.entries) {
            val out=ByteArrayOutputStream(); val counts=mutableListOf<Int>()
            val result=ContactExport.write(rows,format,options,out,progress={n,_->counts+=n})
            assertEquals(3,result.count); assertEquals(3,counts.last())
            target?.resolve("special.${format.extension}")?.writeBytes(out.toByteArray())
            when(format) {
                ContactFormat.JSON -> assertTrue(out.toString("UTF-8").contains("\\u0001"))
                ContactFormat.TXT -> assertTrue(out.toString("UTF-8").startsWith("real_name_suffix\tadded_at"))
                ContactFormat.CSV -> assertTrue(out.toString("UTF-8").lines().first().startsWith("wxid / chatroom,"))
                ContactFormat.HTML -> assertTrue(out.toString("UTF-8").contains("<table>"))
                ContactFormat.XML -> {
                    val doc=DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(out.toByteArray().inputStream())
                    assertEquals(3,doc.getElementsByTagName("contact").length)
                    assertTrue(out.toString("UTF-8").contains("base64-utf8"))
                }
                ContactFormat.XLSX -> ZipInputStream(out.toByteArray().inputStream()).use { zip ->
                    var sheet=""
                    while(true) { val entry=zip.nextEntry ?: break; val b=zip.readBytes()
                        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(b.inputStream())
                        if(entry.name.endsWith("sheet1.xml")) sheet=b.toString(Charsets.UTF_8)
                    }
                    assertFalse(sheet.contains("<f>"));assertTrue(sheet.contains("t=\"inlineStr\""))
                    assertTrue(sheet.contains("_x005F_x0041_"));assertTrue(sheet.contains("_x0001_"))
                    assertTrue(sheet.contains(rows[0].id))
                }
            }
        }
    }
    @Test fun pureIdsAndEmpty() {
        val out=ByteArrayOutputStream();ContactExport.write(rows,ContactFormat.TXT,ContactExportOptions(),out)
        assertEquals(rows.joinToString("\n",postfix="\n") {it.id},out.toString("UTF-8"))
        val empty=ByteArrayOutputStream();ContactExport.write(emptyList(),ContactFormat.JSON,ContactExportOptions(),empty)
        assertEquals("[\n\n]\n",empty.toString("UTF-8"))
    }
    @Test(expected=java.util.concurrent.CancellationException::class) fun cancellation() {
        ContactExport.write(rows,ContactFormat.XLSX,options,ByteArrayOutputStream(),cancelled={true})
    }
    @Test(expected=IllegalArgumentException::class) fun noDuplicateFields() { ContactExportOptions(listOf(ContactField.ID,ContactField.ID)) }
}
