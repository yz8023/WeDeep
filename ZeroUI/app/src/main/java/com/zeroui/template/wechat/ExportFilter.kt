package com.zeroui.template.wechat

/**
 * Message filter for one export run. Empty fields mean "no restriction".
 * Times are epoch milliseconds, matching [ChatMessage.time].
 */
data class ExportFilter(
    val categories: Set<ChatCategory> = emptySet(),
    val startMs: Long? = null,
    val endMs: Long? = null,
    val keyword: String = "",
) {
    private val needle = keyword.trim()

    val isEmpty: Boolean get() = categories.isEmpty() && startMs == null && endMs == null && needle.isEmpty()

    fun matches(m: ChatMessage): Boolean {
        if (categories.isNotEmpty() && categories.none { it.matches(m.content.kind) }) return false
        if (startMs != null && m.time < startMs) return false
        if (endMs != null && m.time > endMs) return false
        if (needle.isNotEmpty() && !m.content.text.contains(needle, ignoreCase = true)) return false
        return true
    }
}
