package app.wedeep.core.contacts

import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Source values only: no display-name substitution, inferred date, or inferred real name. */
data class ContactRecord(val id: String, val nickname: String = "", val remark: String = "", val wechatId: String = "",
                         val isGroup: Boolean = false, val addedAt: String = "", val realNameSuffix: String = "",
                         val gender: String = "", val region: String = "", val signature: String = "",
                         /** Group only: member count and "昵称(wxid)" entries joined by "；". */
                         val memberCount: String = "", val members: String = "",
                         /** Avatar as a data: URI, filled only when the avatar field is selected. */
                         val avatar: String = "") {
    fun value(field: ContactField): String = when (field) {
        ContactField.ID -> id
        ContactField.NICKNAME -> nickname
        ContactField.REMARK -> remark
        ContactField.WECHAT_ID -> wechatId
        ContactField.ADDED_AT -> addedAt
        ContactField.REAL_NAME_SUFFIX -> realNameSuffix
        ContactField.KIND -> if (isGroup) "群聊" else "联系人"
        ContactField.GENDER -> gender
        ContactField.REGION -> region
        ContactField.SIGNATURE -> signature
        ContactField.MEMBER_COUNT -> memberCount
        ContactField.MEMBERS -> members
        ContactField.AVATAR -> avatar
    }
}
enum class ContactField(val key: String, val label: String) {
    ID("id", "wxid / chatroom"), NICKNAME("nickname", "昵称"), REMARK("remark", "备注"),
    WECHAT_ID("wechat_id", "微信号"), KIND("kind", "类型"), GENDER("gender", "性别"), REGION("region", "地区"),
    SIGNATURE("signature", "个性签名"), MEMBER_COUNT("member_count", "群人数"), MEMBERS("members", "群成员"),
    AVATAR("avatar", "头像"), ADDED_AT("added_at", "添加时间"), REAL_NAME_SUFFIX("real_name_suffix", "实名尾字")
}
enum class ContactFormat(val extension: String, val mime: String) {
    TXT("txt", "text/plain"), JSON("json", "application/json"), XML("xml", "application/xml"),
    CSV("csv", "text/csv"), HTML("html", "text/html"),
    XLSX("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
}
data class ContactExportOptions(val fields: List<ContactField> = listOf(ContactField.ID), val txtHeader: Boolean = false) {
    init { require(fields.isNotEmpty() && fields.distinct().size == fields.size) }
}
data class ContactExportResult(val count: Int, val missing: Map<String, Int>)

object ContactExport {
    /** Close/commit output is caller-owned; cancelled/failed outputs should be removed by the caller. */
    fun write(rows: List<ContactRecord>, format: ContactFormat, options: ContactExportOptions, output: OutputStream,
              cancelled: () -> Boolean = { false }, progress: (Int, Int) -> Unit = { _, _ -> }): ContactExportResult {
        val missing = options.fields.associate { f -> f.key to rows.count { it.value(f).isEmpty() } }
        fun tick(index: Int) { if (cancelled()) throw CancellationException("cancelled"); progress(index, rows.size) }
        tick(0)
        if (format == ContactFormat.XLSX) writeXlsx(rows, options, output, ::tick)
        else {
            val writer = OutputStreamWriter(output, Charsets.UTF_8)
            when (format) {
                ContactFormat.TXT -> {
                    if (options.txtHeader) writer.append(options.fields.joinToString("\t") { it.key }).append('\n')
                    rows.forEachIndexed { i, row ->
                        tick(i); writer.append(options.fields.joinToString("\t") { txt(row.value(it)) }).append('\n')
                    }
                }
                ContactFormat.JSON -> {
                    writer.append("[\n")
                    rows.forEachIndexed { i, row ->
                        tick(i); if (i > 0) writer.append(",\n")
                        writer.append("  {")
                        options.fields.forEachIndexed { n, field ->
                            if (n > 0) writer.append(',')
                            writer.append(json(field.key)).append(':').append(json(row.value(field)))
                        }
                        writer.append('}')
                    }
                    writer.append("\n]\n")
                }
                ContactFormat.XML -> {
                    writer.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<contacts version=\"1\">\n")
                    rows.forEachIndexed { i, row ->
                        tick(i); writer.append("<contact>")
                        for (field in options.fields) {
                            val value = row.value(field)
                            val binary = !validXml(value)
                            writer.append('<').append(field.key)
                            if (binary) writer.append(" encoding=\"base64-utf8\"")
                            writer.append('>').append(if (binary) Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8)) else xml(value))
                                .append("</").append(field.key).append('>')
                        }
                        writer.append("</contact>\n")
                    }
                    writer.append("</contacts>\n")
                }
                ContactFormat.CSV -> {
                    writer.append(options.fields.joinToString(",") { csv(it.label) }).append("\r\n")
                    rows.forEachIndexed { i, row ->
                        tick(i); writer.append(options.fields.joinToString(",") { csv(row.value(it)) }).append("\r\n")
                    }
                }
                ContactFormat.HTML -> {
                    writer.append("<!doctype html>\n<html><head><meta charset=\"utf-8\"><title>导出</title>")
                    writer.append("<style>body{font-family:sans-serif}table{border-collapse:collapse}td,th{border:1px solid #ccc;padding:4px 8px;vertical-align:middle}img{width:40px;height:40px;border-radius:6px}</style>")
                    writer.append("</head><body><table><tr>")
                    options.fields.forEach { writer.append("<th>").append(xml(it.label)).append("</th>") }
                    writer.append("</tr>\n")
                    rows.forEachIndexed { i, row ->
                        tick(i); writer.append("<tr>")
                        options.fields.forEach { field ->
                            val value = row.value(field)
                            writer.append("<td>")
                            if (field == ContactField.AVATAR && value.startsWith("data:")) writer.append("<img src=\"").append(value).append("\">")
                            else writer.append(xml(value))
                            writer.append("</td>")
                        }
                        writer.append("</tr>\n")
                    }
                    writer.append("</table></body></html>\n")
                }
                else -> Unit
            }
            writer.flush()
        }
        tick(rows.size)
        return ContactExportResult(rows.size, missing)
    }
    private fun csv(text: String): String =
        if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + text.replace("\"", "\"\"") + "\"" else text
    private fun txt(text: String): String = text.replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n")
    private fun json(text: String): String = buildString {
        append('"')
        for (c in text) when (c) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (c.code < 32 || Character.isSurrogate(c)) append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }
    private fun validXml(text: String): Boolean = text.codePoints().allMatch { it == 9 || it == 10 || it == 13 || it in 0x20..0xd7ff || it in 0xe000..0xfffd || it in 0x10000..0x10ffff }
    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;").replace("\r", "&#13;")
    /** OOXML ST_Xstring escaping, including literal escape-looking strings and XML-invalid controls. */
    private fun excel(text: String): String {
        val escaped = Regex("_x[0-9a-fA-F]{4}_").replace(text) { "_x005F_" + it.value.substring(1) }
        return buildString {
            for (c in escaped) if ((c.code < 32 && c !in listOf('\t','\n','\r')) || c.code in 0xfffe..0xffff)
                append("_x%04X_".format(c.code)) else append(c)
        }
    }
    private fun writeXlsx(rows: List<ContactRecord>, options: ContactExportOptions, output: OutputStream, tick: (Int) -> Unit) {
        require(rows.size <= 1_048_575) { "XLSX row limit exceeded" }
        val zip = ZipOutputStream(output)
        fun entry(name: String, content: (Writer) -> Unit) {
            zip.putNextEntry(ZipEntry(name).apply { time = 0 })
            val writer = OutputStreamWriter(zip, Charsets.UTF_8); content(writer); writer.flush(); zip.closeEntry()
        }
        entry("[Content_Types].xml") { it.write("""<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>""") }
        entry("_rels/.rels") { it.write("""<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""") }
        entry("xl/workbook.xml") { it.write("""<?xml version="1.0" encoding="UTF-8"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Contacts" sheetId="1" r:id="rId1"/></sheets></workbook>""") }
        entry("xl/_rels/workbook.xml.rels") { it.write("""<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""") }
        entry("xl/worksheets/sheet1.xml") { writer ->
            writer.append("""<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
            fun row(index: Int, values: List<String>) {
                writer.append("<row r=\"").append(index.toString()).append("\">")
                for ((column, value) in values.withIndex()) {
                    require(value.length <= 32767) { "XLSX cell exceeds 32767 UTF-16 units" }
                    writer.append("<c r=\"").append(('A'.code + column).toChar()).append(index.toString()).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                        .append(xml(excel(value))).append("</t></is></c>")
                }
                writer.append("</row>")
            }
            row(1, options.fields.map { it.key })
            rows.forEachIndexed { i, record -> tick(i); row(i + 2, options.fields.map(record::value)) }
            writer.append("</sheetData></worksheet>")
        }
        zip.finish(); zip.flush()
    }
}
