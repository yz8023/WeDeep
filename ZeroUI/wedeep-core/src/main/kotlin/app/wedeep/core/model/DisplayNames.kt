package app.wedeep.core.model

/** Raw names are never normalized, stripped or persisted with changed code points. */
object DisplayNames {
    fun hasVisibleGlyph(text: String): Boolean = text.codePoints().anyMatch { cp ->
        val t = Character.getType(cp)
        !Character.isWhitespace(cp) && !Character.isSpaceChar(cp) &&
            t !in setOf(Character.FORMAT.toInt(), Character.CONTROL.toInt(),
                Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(),
                Character.COMBINING_SPACING_MARK.toInt(), Character.SURROGATE.toInt()) &&
            cp !in setOf(0x034f, 0x115f, 0x1160, 0x17b4, 0x17b5, 0x2800, 0x3164, 0xffa0)
    }
    fun display(raw: String, id: String): String = if (hasVisibleGlyph(raw)) raw else "[不可见名称] $id"
    fun preferred(remark: String, nickname: String, id: String): String = when {
        hasVisibleGlyph(remark) -> remark
        hasVisibleGlyph(nickname) -> nickname
        remark.isNotEmpty() || nickname.isNotEmpty() -> display(remark + nickname, id)
        else -> id
    }
    fun unicode(raw: String): String = raw.codePoints().toArray().joinToString(" ") { cp -> "U+%04X".format(cp) }
}
