package app.wedeep.core.export

import java.io.Closeable
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Streams one worksheet into an .xlsx package. Rows are written as they arrive, so a long
 * conversation never has to fit in memory. Cells are inline strings (no formulas).
 */
class XlsxStreamWriter(output: OutputStream, private val sheetName: String = "Messages") : Closeable {
    private val zip = ZipOutputStream(output)
    private val sheet: OutputStreamWriter
    private var rowIndex = 0
    private var finished = false

    init {
        zip.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml").apply { time = 0 })
        sheet = OutputStreamWriter(zip, Charsets.UTF_8)
        sheet.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
            .append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>")
    }

    fun row(values: List<String>) {
        check(!finished) { "workbook already finished" }
        require(rowIndex < MaxRows) { "XLSX row limit exceeded" }
        rowIndex++
        sheet.append("<row r=\"").append(rowIndex.toString()).append("\">")
        values.forEachIndexed { column, value ->
            sheet.append("<c r=\"").append(columnName(column)).append(rowIndex.toString())
                .append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                .append(cell(value))
                .append("</t></is></c>")
        }
        sheet.append("</row>")
    }

    /** Closes the sheet and writes the package parts. Safe to call once. */
    fun finish() {
        if (finished) return
        finished = true
        sheet.append("</sheetData></worksheet>")
        sheet.flush()
        zip.closeEntry()
        entry("[Content_Types].xml", CONTENT_TYPES)
        entry("_rels/.rels", ROOT_RELS)
        entry("xl/workbook.xml", workbook())
        entry("xl/_rels/workbook.xml.rels", WORKBOOK_RELS)
        zip.finish()
        zip.flush()
    }

    override fun close() {
        finish()
        zip.close()
    }

    private fun entry(name: String, content: String) {
        zip.putNextEntry(ZipEntry(name).apply { time = 0 })
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun workbook(): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" " +
            "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" +
            "<sheets><sheet name=\"${xml(sheetName)}\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"

    companion object {
        const val MaxRows = 1_048_575
        private const val MaxCellUnits = 32_767

        private val CONTENT_TYPES = """<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>"""
        private val ROOT_RELS = """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>"""
        private val WORKBOOK_RELS = """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>"""

        internal fun columnName(index: Int): String {
            var n = index + 1
            val sb = StringBuilder()
            while (n > 0) {
                val rem = (n - 1) % 26
                sb.insert(0, ('A'.code + rem).toChar())
                n = (n - 1) / 26
            }
            return sb.toString()
        }

        /** Escapes XML, OOXML "_xHHHH_" look-alikes and control characters; trims to the cell limit. */
        internal fun cell(text: String): String {
            val escaped = Regex("_x[0-9a-fA-F]{4}_").replace(text) { "_x005F_" + it.value.substring(1) }
            val clean = buildString {
                for (c in escaped) {
                    if ((c.code < 32 && c != '\t' && c != '\n' && c != '\r') || c.code in 0xfffe..0xffff) {
                        append("_x%04X_".format(c.code))
                    } else append(c)
                }
            }
            return xml(if (clean.length > MaxCellUnits) clean.substring(0, MaxCellUnits) else clean)
        }

        internal fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")
    }
}
