package com.zeroui.template.wechat

@Suppress("UNUSED_PARAMETER")
class ChatEditorRepository(hub: WeChatHub) {
    fun setMessageTime(account: String, msgId: Long, newTimeMs: Long, zone: String = "UTC", cancelled: () -> Boolean = { false }): String =
        throw UnsupportedOperationException("editing is unavailable in this build")

    fun setMessageContent(account: String, msgId: Long, newContent: String, cancelled: () -> Boolean = { false }): String =
        throw UnsupportedOperationException("editing is unavailable in this build")
}

@Suppress("UNUSED_PARAMETER")
class LiveWriter(hub: WeChatHub, repo: ChatEditorRepository)
