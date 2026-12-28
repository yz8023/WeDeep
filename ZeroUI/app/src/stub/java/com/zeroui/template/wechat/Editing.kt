package com.zeroui.template.wechat

@Suppress("UNUSED_PARAMETER")
class ChatEditorRepository(hub: WeChatHub) {
    fun sendText(account: String, talker: String, text: String, cancelled: () -> Boolean = { false }): Long =
        throw UnsupportedOperationException("editing is unavailable in this build")

    fun sendMedia(account: String, talker: String, source: java.io.File, video: Boolean, cancelled: () -> Boolean = { false }): Long =
        throw UnsupportedOperationException("editing is unavailable in this build")

    fun sendVoice(account: String, talker: String, pcm: java.io.File, durationMs: Long, cancelled: () -> Boolean = { false }): Long =
        throw UnsupportedOperationException("editing is unavailable in this build")

    fun pendingMessages(account: String, talker: String): List<ChatMessage> = emptyList()

    fun setMessageTime(account: String, msgId: Long, newTimeMs: Long, zone: String = "UTC", cancelled: () -> Boolean = { false }): String =
        throw UnsupportedOperationException("editing is unavailable in this build")

    fun setMessageContent(account: String, msgId: Long, newContent: String, cancelled: () -> Boolean = { false }): String =
        throw UnsupportedOperationException("editing is unavailable in this build")
}

@Suppress("UNUSED_PARAMETER")
class LiveWriter(hub: WeChatHub, repo: ChatEditorRepository)
