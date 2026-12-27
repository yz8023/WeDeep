package com.zeroui.template.feature.wechat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.wedeep.core.model.Kind
import com.zeroui.kit.components.AccentBanner
import com.zeroui.kit.components.Badge
import com.zeroui.kit.components.ButtonVariant
import com.zeroui.kit.components.Text
import com.zeroui.kit.components.TextButton
import com.zeroui.kit.components.TextField
import com.zeroui.kit.components.ZeroPageFrame
import com.zeroui.kit.theme.ZeroTheme
import com.zeroui.template.core.appViewModel
import com.zeroui.template.navigation.AppRoute
import com.zeroui.template.wechat.ChatCategory
import com.zeroui.template.wechat.ChatMessage
import com.zeroui.template.wechat.WeChatHub
import com.zeroui.template.wechat.searchMessages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SearchLimit = 500

data class ConversationSearchUi(
    val keyword: String = "",
    /** Selected types; empty means every type. */
    val categories: Set<ChatCategory> = emptySet(),
    val searching: Boolean = false,
    val searched: Boolean = false,
    val hits: List<ChatMessage> = emptyList(),
    val error: String = "",
    val invalidated: Boolean = false,
    val hash: String? = null,
    val selfUser: String? = null,
)

/** Keyword and type search inside one conversation; results are read-only. */
class ConversationSearchViewModel(private val hub: WeChatHub, private val talker: String) : ViewModel() {
    private val accountId = hub.current.value
    private val state = MutableStateFlow(ConversationSearchUi(hash = accountId))
    val ui = state.asStateFlow()

    init {
        viewModelScope.launch {
            val self = accountId?.let { withContext(Dispatchers.IO) { hub.workspace.readMeta(it)?.selfUser } }
            state.update { it.copy(selfUser = self) }
        }
        viewModelScope.launch {
            hub.current.collect { current ->
                if (current != accountId) state.update { it.copy(invalidated = true, hits = emptyList()) }
            }
        }
    }

    fun setKeyword(value: String) = state.update { it.copy(keyword = value) }

    /** Multi-select: tapping a type only toggles it; the search button runs the query. */
    fun toggle(category: ChatCategory) {
        state.update { s ->
            val next = if (category in s.categories) s.categories - category else s.categories + category
            s.copy(categories = next)
        }
    }

    fun clearTypes() = state.update { it.copy(categories = emptySet()) }

    fun search() {
        val snapshot = state.value
        if (snapshot.invalidated || accountId == null) return
        if (snapshot.keyword.isBlank() && snapshot.categories.isEmpty()) {
            state.update { it.copy(error = "请输入关键词，或选择至少一种消息类型") }
            return
        }
        state.update { it.copy(searching = true, error = "") }
        viewModelScope.launch {
            try {
                val hits = withContext(Dispatchers.IO) {
                    hub.db(accountId)?.searchMessages(
                        talker,
                        snapshot.keyword.trim(),
                        snapshot.categories,
                        SearchLimit,
                    ).orEmpty()
                }
                if (hub.current.value != accountId) return@launch
                state.update { it.copy(searching = false, searched = true, hits = hits) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.update { it.copy(searching = false, error = "搜索失败：${e.message.orEmpty().take(120)}") }
            }
        }
    }
}

/** Search one conversation. Media results render as they do in the chat and open on tap. */
@Composable
fun ConversationSearchScreen(talker: String, onBack: () -> Unit, onNavigate: (AppRoute) -> Unit) {
    val hub = LocalHub.current
    val account = remember { hub.current.value }
    val vm = appViewModel(key = "conv-search-$account-$talker") { ConversationSearchViewModel(hub, talker) }
    val ui by vm.ui.collectAsStateWithLifecycle()
    var viewerStart by remember { mutableStateOf<Pair<Long, Rect?>?>(null) }
    val images = remember(ui.hits) {
        ui.hits.filter { it.content.kind == Kind.Image }.map { ViewerItem(it.msgId, it.mediaName, it.senderName, it.time) }
    }
    val itemModifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)

    ZeroPageFrame(title = "搜索聊天记录", onBack = onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item {
                TextField(
                    value = ui.keyword,
                    onValueChange = vm::setKeyword,
                    label = "关键词（可留空，仅按类型筛选）",
                    singleLine = true,
                    enabled = !ui.invalidated,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { vm.search() }),
                    modifier = itemModifier.fillMaxWidth(),
                )
            }
            item {
                Row(
                    itemModifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Badge(
                        text = "全部",
                        accent = ui.categories.isEmpty(),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(end = 6.dp).clickable(enabled = !ui.invalidated && !ui.searching) { vm.clearTypes() },
                    )
                    ChatCategory.entries.forEach { category ->
                        Badge(
                            text = category.label,
                            accent = category in ui.categories,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(end = 6.dp).clickable(enabled = !ui.invalidated && !ui.searching) { vm.toggle(category) },
                        )
                    }
                }
            }
            item {
                TextButton(
                    text = if (ui.searching) "搜索中…" else "搜索关键词",
                    variant = ButtonVariant.Primary,
                    enabled = !ui.searching && !ui.invalidated,
                    onClick = { vm.search() },
                    modifier = itemModifier.fillMaxWidth(),
                )
            }
            if (ui.error.isNotEmpty()) item { AccentBanner(ui.error, itemModifier, danger = true) }
            if (ui.invalidated) item { AccentBanner("账号已切换，请返回重新打开", itemModifier, danger = true) }
            if (ui.searched && !ui.searching) {
                item {
                    Text(
                        if (ui.hits.isEmpty()) "没有匹配的消息" else "共 ${ui.hits.size} 条（最多显示 $SearchLimit 条）",
                        fontSize = 12.sp,
                        color = ZeroTheme.colors.contentMuted,
                        modifier = itemModifier,
                    )
                }
            }
            items(ui.hits, key = { it.msgId }) { m ->
                Column(itemModifier.fillMaxWidth()) {
                    MessageRow(
                        hash = ui.hash,
                        selfUser = ui.selfUser,
                        hub = hub,
                        m = m,
                        showSender = talker.endsWith("@chatroom"),
                        keyword = ui.keyword.trim(),
                        onImage = { msg, bounds -> viewerStart = msg.msgId to bounds },
                        onEditTime = {},
                        onEditContent = {},
                        readOnly = true,
                    )
                    TextButton(
                        text = "定位到聊天",
                        onClick = { onNavigate(AppRoute.Chat(talker, m.msgId)) },
                        modifier = Modifier.padding(start = 52.dp),
                    )
                }
            }
        }
    }

    viewerStart?.let { (start, bounds) ->
        ImageViewer(
            images,
            images.indexOfFirst { it.msgId == start }.coerceAtLeast(0),
            ui.hash,
            sourceBounds = bounds,
            sourceCorner = 12.dp,
            onJumpToMessage = { id -> viewerStart = null; onNavigate(AppRoute.Chat(talker, id)) },
        ) { viewerStart = null }
    }
}
