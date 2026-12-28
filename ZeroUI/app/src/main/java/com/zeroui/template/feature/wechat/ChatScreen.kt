package com.zeroui.template.feature.wechat

import com.zeroui.kit.glass.rememberSquircleShape
import com.zeroui.kit.components.HorizontalDivider
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.BoxScope
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import com.zeroui.kit.components.TextButton
import com.zeroui.kit.components.TextField
import com.zeroui.kit.components.ManagedDialog
import com.zeroui.kit.components.ManagedBottomSheet
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.border
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import com.zeroui.kit.components.Badge
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.colorResource
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.wedeep.core.model.Kind
import com.zeroui.kit.components.Icon
import com.zeroui.kit.components.IconButton
import com.zeroui.kit.components.Text
import com.zeroui.kit.components.ZeroPageFrame
import com.zeroui.kit.theme.ZeroTheme
import com.zeroui.template.R
import com.zeroui.template.core.appViewModel
import com.zeroui.template.navigation.AppRoute
import com.zeroui.template.wechat.ChatMessage
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import top.yukonga.miuix.kmp.icon.extended.Search
import top.yukonga.miuix.kmp.icon.extended.Contacts
import com.zeroui.template.wechat.GroupMember
import com.zeroui.template.wechat.groupMembers
import com.zeroui.template.wechat.WeChatHub
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Image as ImageIcon
import top.yukonga.miuix.kmp.icon.extended.Import
import top.yukonga.miuix.kmp.icon.extended.Play
import top.yukonga.miuix.kmp.icon.extended.Edit

private const val GapMs = 5 * 60 * 1000L

data class ChatUi(
    val loading: Boolean = true,
    val title: String = "",
    val hash: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val hasOlder: Boolean = false,
    val hasNewer: Boolean = false,
    val scrollTo: Long? = null,
    val error: Boolean = false,
    val selfUser: String? = null,
    val invalidated: Boolean = false,
    val searchText: String = "",
    val hitIds: List<Long> = emptyList(),
    val hitIndex: Int = -1,
    val searching: Boolean = false,
    val notice: String = "",
    val senderFilter: String? = null,
)

class ChatViewModel(private val hub: WeChatHub, private val talker: String, private val focus: Long, initialSender: String? = null) : ViewModel() {
    private val state = MutableStateFlow(ChatUi())
    val ui: StateFlow<ChatUi> = state.asStateFlow()
    private val accountId = hub.current.value
    private var busy = false
    private var pageJob: Job? = null
    private var searchJob: Job? = null

    init {
        viewModelScope.launch {
            hub.current.collect { current ->
                if (current != accountId) {
                    pageJob?.cancel(); searchJob?.cancel()
                    state.value = ChatUi(loading = false, invalidated = true, notice = "账号已切换，请返回重新进入会话")
                }
            }
        }
        pageJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val hash = accountId ?: return@withContext null
                    val db = hub.db(hash) ?: return@withContext null
                    val messages = if (focus > 0) db.window(talker, focus) else db.older(talker, null, PageSize)
                    ChatUi(loading = false, title = db.displayName(talker), hash = hash,
                        selfUser = hub.workspace.readMeta(hash)?.selfUser?.takeIf { it.isNotBlank() }, messages = messages,
                        senderFilter = initialSender,
                        hasOlder = messages.firstOrNull()?.let { db.older(talker,it.msgId,1).isNotEmpty() } == true,
                        hasNewer = messages.lastOrNull()?.let { db.newer(talker,it.msgId,1).isNotEmpty() } == true,
                        scrollTo = if(focus > 0) focus else messages.lastOrNull()?.msgId,
                        notice = if(focus > 0 && messages.isEmpty()) "目标消息已删除或不属于当前会话" else "")
                }
                if (valid()) state.value = result ?: ChatUi(loading = false, error = true)
                refreshPending()
            } catch (_: CancellationException) { } catch (_: Exception) {
                if(valid()) state.update { it.copy(loading = false,error = true) }
            }
        }
    }

    private fun valid() = !state.value.invalidated && accountId != null && hub.current.value == accountId
    fun consumeScroll() = state.update { it.copy(scrollTo = null) }

    fun loadOlder() = page(older = true)
    fun loadNewer() = page(older = false)
    private fun page(older: Boolean) {
        val current = state.value
        if(!valid() || busy || current.loading || (if(older) !current.hasOlder else !current.hasNewer)) return
        val anchor = (if(older) current.messages.firstOrNull() else current.messages.lastOrNull()) ?: return
        busy = true
        pageJob = viewModelScope.launch {
            try {
                val batch = withContext(Dispatchers.IO) {
                    val db = hub.db(accountId!!) ?: return@withContext emptyList()
                    if(older) db.older(talker,anchor.msgId,PageSize) else db.newer(talker,anchor.msgId,PageSize)
                }
                if(valid()) state.update {
                    if(older) it.copy(messages = (batch+it.messages).distinctBy { m -> m.msgId },hasOlder = batch.size == PageSize)
                    else it.copy(messages = (it.messages+batch).distinctBy { m -> m.msgId },hasNewer = batch.size == PageSize)
                }
            } catch (_: CancellationException) { } catch (_: Exception) {
                if(valid()) state.update { it.copy(notice = "分页读取失败，请重新进入会话") }
            } finally { busy = false }
        }
    }

    fun search(text: String) {
        if(!valid()) return
        searchJob?.cancel()
        state.update { it.copy(searchText = text,hitIds = emptyList(),hitIndex = -1,searching = text.isNotBlank(),notice = "") }
        if(text.isBlank()) return
        searchJob = viewModelScope.launch {
            try {
                kotlinx.coroutines.delay(250)
                val ids = withContext(Dispatchers.IO) { hub.db(accountId!!)?.searchMessageIds(talker,text).orEmpty() }
                if(valid() && state.value.searchText == text) {
                    state.update { it.copy(hitIds = ids,hitIndex = if(ids.isEmpty()) -1 else 0,searching = false,notice = if(ids.isEmpty()) "没有匹配的消息" else "") }
                    ids.firstOrNull()?.let(::jumpTo)
                }
            } catch (_: CancellationException) { } catch (_: Exception) {
                if(valid()) state.update { it.copy(searching = false,notice = "搜索读取失败") }
            }
        }
    }

    fun moveHit(delta: Int) {
        val current = state.value
        if(!valid() || current.hitIds.isEmpty()) return
        val next = Math.floorMod(current.hitIndex+delta,current.hitIds.size)
        state.update { it.copy(hitIndex = next) }
        jumpTo(current.hitIds[next])
    }

    fun jumpTo(msgId: Long) {
        if(!valid()) return
        pageJob?.cancel(); busy = true
        pageJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val db = hub.db(accountId!!) ?: return@withContext null
                    val messages = db.window(talker,msgId)
                    Triple(messages, messages.firstOrNull()?.let { db.older(talker,it.msgId,1).isNotEmpty() } == true,
                        messages.lastOrNull()?.let { db.newer(talker,it.msgId,1).isNotEmpty() } == true)
                }
                if(valid() && result != null) state.update {
                    if(result.first.isEmpty()) it.copy(notice = "目标消息已删除或不属于当前会话")
                    else it.copy(messages = result.first,hasOlder = result.second,hasNewer = result.third,scrollTo = msgId,notice = "")
                }
            } catch (_: CancellationException) { } catch (_: Exception) {
                if(valid()) state.update { it.copy(notice = "消息定位失败") }
            } finally { busy = false }
        }
    }

    fun jumpDate(instantMs: Long) {
        if(!valid()) return
        viewModelScope.launch {
            val id = withContext(Dispatchers.IO) { hub.db(accountId!!)?.firstAtOrAfter(talker,instantMs) }
            if(valid()) {
                if(id == null) state.update { it.copy(notice = "所选日期之后没有消息") }
                else jumpTo(id)
            }
        }
    }
    fun filterSender(username: String?) {
        if(!valid()) return
        state.update {
            it.copy(senderFilter = username, notice = username?.let { name -> "已筛选 $name 的发言，可点上方“全部”恢复" } ?: "")
        }
    }

    /** Writes one message time into the edit draft; the chat keeps reading the verified baseline. */
    fun applyTime(msgId: Long, ms: Long) {
        if(!valid()) return
        viewModelScope.launch {
            try {
                val notice = withContext(Dispatchers.IO) { hub.editorRepo.setMessageTime(accountId!!, msgId, ms) }
                if(valid()) state.update { it.copy(notice = "$notice（编辑副本，写回微信后生效）") }
            } catch (_: CancellationException) { } catch (e: Exception) {
                if(valid()) state.update { it.copy(notice = "修改时间失败：${e.message.orEmpty().take(140)}") }
            }
        }
    }

    fun applyContent(msgId: Long, text: String) {
        if(!valid()) return
        viewModelScope.launch {
            try {
                val notice = withContext(Dispatchers.IO) { hub.editorRepo.setMessageContent(accountId!!, msgId, text) }
                if(valid()) state.update { it.copy(notice = "$notice（编辑副本，写回微信后生效）") }
            } catch (_: CancellationException) { } catch (e: Exception) {
                if(valid()) state.update { it.copy(notice = "编辑内容失败：${e.message.orEmpty().take(140)}") }
            }
        }
    }

    /** Messages sent into the edit copy; they are not in the original copy, so they are merged here. */
    private fun refreshPending() {
        val account = accountId ?: return
        viewModelScope.launch {
            val pending = try {
                withContext(Dispatchers.IO) { hub.editorRepo.pendingMessages(account, talker) }
            } catch (_: CancellationException) { return@launch } catch (_: Exception) { return@launch }
            if (pending.isEmpty() || !valid()) return@launch
            state.update { s ->
                val merged = (s.messages + pending).distinctBy { it.msgId }.sortedWith(compareBy<ChatMessage>({ it.time }, { it.msgId }))
                s.copy(messages = merged, scrollTo = if (focus > 0) s.scrollTo else merged.last().msgId)
            }
        }
    }

    /** Writes one text message into the edit copy; it appears in this chat at once. */
    fun send(text: String) {
        if (!valid() || text.isBlank()) return
        val account = accountId ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { hub.editorRepo.sendText(account, talker, text) }
                if (valid()) {
                    state.update { it.copy(notice = "已写入编辑副本，写回微信后生效") }
                    refreshPending()
                }
            } catch (_: CancellationException) { } catch (e: Exception) {
                if (valid()) state.update { it.copy(notice = "发送失败：${e.message.orEmpty().take(140)}") }
            }
        }
    }

    /** Writes a picked picture or video into the edit copy, like a text message. */
    fun sendMedia(uri: android.net.Uri, video: Boolean) {
        if (!valid()) return
        val account = accountId ?: return
        viewModelScope.launch {
            var staged: java.io.File? = null
            try {
                staged = withContext(Dispatchers.IO) { hub.stageUpload(uri, if (video) MaxVideoBytes else MaxImageBytes) }
                withContext(Dispatchers.IO) { hub.editorRepo.sendMedia(account, talker, staged, video) }
                if (valid()) {
                    state.update { it.copy(notice = "已写入编辑副本，写回微信后生效") }
                    refreshPending()
                }
            } catch (_: CancellationException) { } catch (e: Exception) {
                if (valid()) state.update { it.copy(notice = "发送失败：${e.message.orEmpty().take(140)}") }
            } finally {
                staged?.delete()
            }
        }
    }

    /** Encodes a recorded clip to SILK and writes a voice message into the edit copy. Takes ownership of [pcm]. */
    fun sendVoice(pcm: java.io.File, durationMs: Long) {
        val account = accountId
        if (!valid() || account == null) {
            pcm.delete()
            return
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { hub.editorRepo.sendVoice(account, talker, pcm, durationMs) }
                if (valid()) {
                    state.update { it.copy(notice = "已写入编辑副本，写回微信后生效") }
                    refreshPending()
                }
            } catch (_: CancellationException) { } catch (e: Exception) {
                if (valid()) state.update { it.copy(notice = "发送失败：${e.message.orEmpty().take(140)}") }
            } finally {
                pcm.delete()
            }
        }
    }

    private companion object {
        const val PageSize = 50
        const val MaxImageBytes = 25L * 1024 * 1024
        const val MaxVideoBytes = 200L * 1024 * 1024
    }
}

fun contentUri(context: Context, file: File): Uri =
    FileProvider.getUriForFile(context, "${context.packageName}.files", file)

fun openExternally(context: Context, file: File, mime: String) {
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(contentUri(context, file), mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(context, context.getString(R.string.wd_no_app_to_open), Toast.LENGTH_SHORT).show()
    }
}

internal fun copyText(context: Context, text: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("message", text))
    Toast.makeText(context, context.getString(R.string.wd_copied), Toast.LENGTH_SHORT).show()
}

@Composable
fun ChatScreen(talker: String, focus: Long, onBack: () -> Unit, onNavigate: (AppRoute) -> Unit, sender: String? = null) {
    val hub = LocalHub.current
    val accountAtEntry = remember { hub.current.value }
    val vm = appViewModel(key = "chat-$accountAtEntry-$talker-$focus-$sender") { ChatViewModel(wechat, talker, focus, sender) }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    var viewerStart by remember { mutableStateOf<Pair<Long, Rect?>?>(null) }
    var members by remember { mutableStateOf<List<GroupMember>>(emptyList()) }
    var showMembers by remember { mutableStateOf(false) }
    var editTimeFor by remember { mutableStateOf<ChatMessage?>(null) }
    var editContentFor by remember { mutableStateOf<ChatMessage?>(null) }
    val isGroup = talker.endsWith("@chatroom")
    LaunchedEffect(ui.invalidated) { if(ui.invalidated) viewerStart = null }
    LaunchedEffect(talker, ui.hash) {
        members = withContext(Dispatchers.IO) { ui.hash?.let { hub.db(it)?.groupMembers(talker) }.orEmpty() }
    }

    LaunchedEffect(ui.scrollTo, ui.messages.size) {
        val target = ui.scrollTo ?: return@LaunchedEffect
        val index = ui.messages.indexOfFirst { it.msgId == target }
        if (index >= 0) {
            listState.scrollToItem(index)
            vm.consumeScroll()
        }
    }
    LaunchedEffect(listState, ui.messages.size) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .collect { (first, last) ->
                if (first <= 3) vm.loadOlder()
                if (last != null && last >= ui.messages.size - 4) vm.loadNewer()
            }
    }

    val shown = remember(ui.messages, ui.senderFilter) {
        val filter = ui.senderFilter
        if (filter == null) ui.messages else ui.messages.filter { (it.senderId ?: it.senderName) == filter }
    }

    ZeroPageFrame(
        title = ui.title.ifBlank { talker },
        onBack = onBack,
        actions = {
            IconButton(enabled = !ui.invalidated,onClick = { onNavigate(AppRoute.ChatSearch(talker)) }) {
                Icon(MiuixIcons.Search, contentDescription = "搜索", tint = ZeroTheme.colors.content)
            }
            if (isGroup) IconButton(enabled = !ui.invalidated,onClick = { showMembers = true }) {
                Icon(MiuixIcons.Contacts, contentDescription = "群成员", tint = ZeroTheme.colors.content)
            }
            IconButton(enabled = !ui.invalidated,onClick = { onNavigate(AppRoute.Export(talker)) }) {
                Icon(MiuixIcons.Import, contentDescription = stringResource(R.string.wd_export), tint = ZeroTheme.colors.content)
            }
            IconButton(enabled = !ui.invalidated,onClick = { onNavigate(AppRoute.ChatEdit(talker)) }) {
                Icon(MiuixIcons.Edit, contentDescription = stringResource(R.string.wd_edit_title), tint = ZeroTheme.colors.content)
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (isGroup && members.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Badge(text = "全部", accent = ui.senderFilter == null, fontSize = 12.sp,
                        modifier = Modifier.padding(end = 6.dp).clickable { vm.filterSender(null) })
                    members.forEach { member ->
                        Badge(text = member.name, accent = ui.senderFilter == member.username, fontSize = 12.sp,
                            modifier = Modifier.padding(end = 6.dp).clickable { vm.filterSender(member.username) })
                    }
                }
            }
            if(ui.notice.isNotEmpty()) Text(ui.notice,Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                color = ZeroTheme.colors.contentMuted, fontSize = 12.sp)
            when {
                ui.invalidated -> Unit
                ui.loading -> LoadingBox()
                ui.error -> StateMessage(stringResource(R.string.wd_chat_error))
                ui.messages.isEmpty() -> StateMessage(stringResource(R.string.wd_chat_empty))
                else -> LazyColumn(state = listState,modifier = Modifier.fillMaxWidth().weight(1f)) {
                    itemsIndexed(shown,key = { _, it -> it.msgId }) { index, m ->
                        val prev = shown.getOrNull(index-1)
                        Column(Modifier.fillMaxWidth().then(if(ui.hitIds.getOrNull(ui.hitIndex) == m.msgId)
                            Modifier.border(2.dp,ZeroTheme.colors.accent,RoundedCornerShape(8.dp)) else Modifier)) {
                            if(prev == null || m.time-prev.time > GapMs) Pill(formatChatTime(m.time))
                            MessageRow(hash = ui.hash,selfUser = ui.selfUser,hub = hub,m = m,showSender = isGroup,
                                keyword = ui.searchText,onImage = { msg,bounds -> viewerStart = msg.msgId to bounds },
                                onEditTime = { editTimeFor = it },onEditContent = { editContentFor = it })
                        }
                    }
                }
            }
            if (!ui.invalidated) ChatComposer(onSend = vm::send, onSendMedia = vm::sendMedia, onSendVoice = vm::sendVoice)
        }
    }

    if (showMembers) {
        ManagedBottomSheet(onDismiss = { showMembers = false }, title = "群成员 · ${members.size} 人") {
            TextButton(text = "导出群成员信息", onClick = { showMembers = false; onNavigate(AppRoute.GroupMembers(talker)) },
                modifier = Modifier.padding(horizontal = 16.dp))
            if (ui.senderFilter != null) {
                TextButton(text = "恢复显示全部成员", onClick = { vm.filterSender(null) }, modifier = Modifier.padding(horizontal = 16.dp))
            }
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(members, key = { it.username }) { member ->
                    Row(
                        Modifier.fillMaxWidth().clickable { showMembers = false; vm.filterSender(member.username) }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Avatar(member.name, size = 34.dp, hash = ui.hash, username = member.username)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(member.name, fontSize = 15.sp)
                            Text(member.username, fontSize = 12.sp, color = ZeroTheme.colors.contentMuted)
                        }
                    }
                }
            }
        }
    }

    editTimeFor?.let { m ->
        MessageTimeDialog(m, onDismiss = { editTimeFor = null }, onConfirm = { ms -> vm.applyTime(m.msgId, ms); editTimeFor = null })
    }
    editContentFor?.let { m ->
        MessageContentDialog(m, onDismiss = { editContentFor = null }, onConfirm = { text -> vm.applyContent(m.msgId, text); editContentFor = null })
    }

    viewerStart?.let { (start, bounds) ->
        val images = remember(ui.messages) {
            ui.messages.filter { it.content.kind == Kind.Image }.map { ViewerItem(it.msgId, it.mediaName, it.senderName, it.time) }
        }
        ImageViewer(images, images.indexOfFirst { it.msgId == start }, ui.hash, sourceBounds = bounds, sourceCorner = 12.dp,
            onJumpToMessage = { id -> viewerStart = null; vm.jumpTo(id) }) { viewerStart = null }
    }
}
private val BodySize = 16.sp
private val BodyLineHeight = 23.sp
private val AvatarSize = 40.dp
private val SideGap = 52.dp

/** Centered label on a tinted block; used for time separators and system notices. */
@Composable
private fun Pill(text: String) {
    Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        Badge(
            text = text,
            accent = false,
            fontSize = 12.sp,
            fontWeight = FontWeight.Normal,
            cornerRadius = 8.dp,
            horizontalPadding = 8.dp,
            verticalPadding = 3.dp,
        )
    }
}

/** Time separator text: time only for today, then day and month, then the full date. */
fun formatChatTime(ms: Long): String {
    val now = java.util.Calendar.getInstance()
    val then = java.util.Calendar.getInstance().apply { timeInMillis = ms }
    val locale = java.util.Locale.getDefault()
    val skeleton = when {
        now.get(java.util.Calendar.YEAR) != then.get(java.util.Calendar.YEAR) -> "yMMMdHHmm"
        now.get(java.util.Calendar.DAY_OF_YEAR) != then.get(java.util.Calendar.DAY_OF_YEAR) -> "MMMdHHmm"
        else -> "HHmm"
    }
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton)
    return java.text.SimpleDateFormat(pattern, locale).format(java.util.Date(ms))
}

@Composable
private fun bubbleColor(mine: Boolean): Color = if (mine) colorResource(R.color.wd_bubble_me) else ZeroTheme.colors.card

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessageRow(
    hash: String?,
    selfUser: String?,
    hub: WeChatHub,
    m: ChatMessage,
    showSender: Boolean,
    keyword: String,
    onImage: (ChatMessage, Rect?) -> Unit,
    onEditTime: (ChatMessage) -> Unit,
    onEditContent: (ChatMessage) -> Unit,
    readOnly: Boolean = false,
) {
    val context = LocalContext.current
    val c = m.content
    var menuBounds by remember(m.msgId) { mutableStateOf<Rect?>(null) }
    var rawVisible by remember(m.msgId) { mutableStateOf(false) }
    val actions = remember(m.msgId, c) {
        buildList {
            add(BubbleAction("复制") { copyText(context, c.text.ifBlank { m.rawContent }) })
            if (!readOnly) {
                add(BubbleAction("修改时间") { onEditTime(m) })
                if (c.kind == Kind.Text || c.kind == Kind.Emoji || c.kind == Kind.Quote) {
                    add(BubbleAction("编辑内容") { onEditContent(m) })
                }
            }
            if (m.rawContent.isNotBlank()) add(BubbleAction("查看原文") { rawVisible = true })
        }
    }
    if (c.kind == Kind.System) {
        var bounds by remember { mutableStateOf<Rect?>(null) }
        var menu by remember { mutableStateOf(false) }
        Box(
            Modifier.onGloballyPositioned { bounds = it.boundsInWindow() }
                .combinedClickable(onClick = {}, onLongClick = { menu = true })
        ) { Pill(c.text) }
        if (menu) {
            bounds?.let {
                BubbleActionMenu(
                    bounds = it,
                    actions = buildList {
                        add(BubbleAction("复制") { copyText(context, c.text) })
                        if (m.rawContent.isNotBlank()) add(BubbleAction("查看原文") { rawVisible = true })
                    },
                    onDismiss = { menu = false },
                )
            }
        }
        if (rawVisible) RawContentDialog(m.rawContent) { rawVisible = false }
        return
    }
    val mine = m.isSend
    val sender = if (showSender && !mine) m.senderName else null
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (mine) {
            Spacer(Modifier.width(SideGap))
        } else {
            Avatar(m.senderName, size = AvatarSize, hash = hash, username = m.senderId ?: m.talker)
            Spacer(Modifier.width(8.dp))
        }
        Column(
            modifier = Modifier.weight(1f, fill = false),
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
        ) {
            MessageContent(hash, hub, m, mine, sender, keyword, onImage, onMenu = { menuBounds = it })
        }
        if (mine) {
            Spacer(Modifier.width(8.dp))
            Avatar(stringResource(R.string.wd_me_initial), size = AvatarSize, hash = hash, username = selfUser)
        } else {
            Spacer(Modifier.width(SideGap))
        }
    }
    menuBounds?.let { bounds ->
        BubbleActionMenu(bounds = bounds, actions = actions, onDismiss = { menuBounds = null })
    }
    if (rawVisible) RawContentDialog(m.rawContent) { rawVisible = false }
}

/** Bubble surface shared by text, voice and card messages; long press opens [onMenu]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    mine: Boolean,
    sender: String?,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onMenu: (Rect) -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = rememberSquircleShape(14.dp)
    var bounds by remember { mutableStateOf<Rect?>(null) }
    Column(
        modifier = modifier
            .onGloballyPositioned { bounds = it.boundsInWindow() }
            .clip(shape)
            .background(bubbleColor(mine))
            .combinedClickable(
                onClick = { onClick?.invoke() },
                onLongClick = { bounds?.let(onMenu) },
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        if (sender != null) {
            Text(
                sender,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = ZeroTheme.colors.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(bottom = 2.dp),
            )
        }
        content()
    }
}

/** Sender label placed above media that has no bubble. */
@Composable
private fun MediaSender(sender: String?) {
    if (sender == null) return
    Box(Modifier.padding(bottom = 4.dp)) {
        Badge(text = sender, accent = false, fontSize = 11.sp, fontWeight = FontWeight.Medium, cornerRadius = 6.dp)
    }
}

@Composable
private fun MessageContent(
    hash: String?,
    hub: WeChatHub,
    m: ChatMessage,
    mine: Boolean,
    sender: String?,
    keyword: String,
    onImage: (ChatMessage, Rect?) -> Unit,
    onMenu: (Rect) -> Unit,
) {
    val context = LocalContext.current
    val c = m.content
    val menuAt: (Rect?) -> Unit = { it?.let(onMenu) }
    val voiceMissing = stringResource(R.string.wd_voice_missing)
    val voiceSilk = stringResource(R.string.wd_voice_silk)
    val voiceFailed = stringResource(R.string.wd_voice_failed)
    val videoMissing = stringResource(R.string.wd_video_missing)
    val scope = rememberCoroutineScope()
    when (c.kind) {
        Kind.Text, Kind.Emoji -> Bubble(mine, sender, onMenu = onMenu) {
            HighlightText(c.text,keyword)
        }
        Kind.Quote -> Bubble(mine, sender, onMenu = onMenu) {
            HighlightText(c.text,keyword)
            c.detail?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it,
                    fontSize = 13.sp,
                    color = ZeroTheme.colors.contentMuted,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(ZeroTheme.colors.contentMuted.copy(alpha = 0.08f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        Kind.Image -> {
            MediaSender(sender)
            val (bmp, done) = rememberMediaBitmap(m.msgId, 480, hub) { hash?.let { hub.media.image(it, m.mediaName,msgId = m.msgId) } }
            if (bmp != null) {
                MediaThumb(bmp.width, bmp.height,onLongClick = menuAt, onClick = { bounds -> onImage(m, bounds) }) { CoverImage(bmp, Modifier.fillMaxSize()) }
            } else {
                Bubble(mine, null, onMenu = onMenu) {
                    Text(if (done) stringResource(R.string.wd_image_missing) else "…", fontSize = 14.sp, color = ZeroTheme.colors.contentMuted)
                }
            }
        }
        Kind.Video -> {
            MediaSender(sender)
            val (bmp, _) = rememberMediaBitmap(m.msgId, 480, hub) { hash?.let { hub.media.videoThumb(it, m.mediaName) } }
            MediaThumb(
                bmp?.width ?: 4,
                bmp?.height ?: 3,
                onLongClick = menuAt,
                onClick = {
                    scope.launch {
                        val file = withContext(Dispatchers.IO) { hash?.let { hub.media.video(it, m.mediaName) } }
                        if (file != null) openExternally(context, file, "video/mp4")
                        else Toast.makeText(context, videoMissing, Toast.LENGTH_SHORT).show()
                    }
                },
            ) {
                if (bmp != null) CoverImage(bmp, Modifier.fillMaxSize()) else Box(Modifier.fillMaxSize().background(ZeroTheme.colors.card))
                Box(
                    modifier = Modifier.align(Alignment.Center).size(44.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.35f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(MiuixIcons.Play, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                if (c.seconds > 0) {
                    Text(
                        formatDuration(c.seconds),
                        color = Color.White,
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                    )
                }
            }
        }
        Kind.Voice -> {
            val playing by hub.voice.playing.collectAsStateWithLifecycle()
            val playback by hub.voice.position.collectAsStateWithLifecycle()
            val isPlaying = playing == m.msgId
            var decoding by remember(m.msgId) { mutableStateOf(false) }
            val width = (84 + c.seconds.coerceAtLeast(1) * 5).coerceAtMost(216).dp
            Bubble(
                mine,
                sender,
                modifier = Modifier.width(width),
                onMenu = onMenu,
                onClick = {
                    if (isPlaying) hub.voice.togglePause()
                    else if(!decoding) scope.launch {
                        decoding = true
                        try {
                            val file = withContext(Dispatchers.IO) {
                                hash?.let { account -> hub.media.voice(account,m.mediaName)?.let {
                                    com.zeroui.template.wechat.SilkDecoder.playable(it,hub.workspace.cache(account))
                                } }
                            }
                            if(hub.current.value == hash) {
                                val message = if(file == null) voiceMissing else if(!hub.voice.play(m.msgId,file)) voiceFailed else null
                                if(message != null) Toast.makeText(context,message,Toast.LENGTH_SHORT).show()
                            }
                        } catch (_: Exception) {
                            if(hub.current.value == hash) Toast.makeText(context,voiceFailed,Toast.LENGTH_SHORT).show()
                        } finally { decoding = false }
                    }
                },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
                    modifier = Modifier.fillMaxWidth().heightIn(min = BodyLineHeight.value.dp),
                ) {
                    val seconds = "${c.seconds.coerceAtLeast(1)}\""
                    if (mine) {
                        Text(seconds, fontSize = BodySize, modifier = Modifier.padding(end = 6.dp))
                        VoiceWave(playing = isPlaying && !playback.paused, facingStart = true)
                    } else {
                        VoiceWave(playing = isPlaying && !playback.paused, facingStart = false)
                        Text(seconds, fontSize = BodySize, modifier = Modifier.padding(start = 6.dp))
                    }
                }
                if(decoding) Text("SILK 本地解码中…",fontSize = 11.sp)
                if(isPlaying) {
                    Text("${playback.positionMs/1000}/${playback.durationMs/1000} 秒 · ${if(playback.paused) "已暂停" else "播放中"}",fontSize = 11.sp)
                    com.zeroui.kit.components.Slider(value = playback.positionMs.toFloat(),onValueChange = { hub.voice.seekTo(it.toInt()) },
                        valueRange = 0f..playback.durationMs.coerceAtLeast(1).toFloat())
                }
            }
        }
        else -> {
            val url = c.url?.takeIf { it.startsWith("http") }
            var open by remember(m.msgId) { mutableStateOf(false) }
            val label = c.text.takeIf { it.startsWith("[") && c.kind != Kind.Unknown }?.substringAfter('[')?.substringBefore(']')
            Bubble(
                mine,
                sender,
                modifier = Modifier.width(248.dp),
                onMenu = onMenu,
                onClick = {
                    if (url != null) {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    } else if (c.raw != null) {
                        open = !open
                    }
                },
            ) {
                Text(
                    c.title?.takeIf { it.isNotBlank() } ?: c.text.removePrefix("[").removeSuffix("]"),
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                c.detail?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        it,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = ZeroTheme.colors.contentMuted,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                if (open && c.raw != null) {
                    Text(c.raw!!, fontSize = 11.sp, color = ZeroTheme.colors.contentMuted, modifier = Modifier.padding(top = 6.dp))
                }
                if (label != null) {
                    HorizontalDivider(modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
                    Text(label, fontSize = 12.sp, color = ZeroTheme.colors.contentMuted)
                }
            }
        }
    }
}

/** Rounded media frame that keeps the picture ratio within a fixed box. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaThumb(width: Int, height: Int, onLongClick: (Rect?) -> Unit = {}, onClick: (Rect?) -> Unit, content: @Composable BoxScope.() -> Unit) {
    var bounds by remember { mutableStateOf<Rect?>(null) }
    val ratio = if (width > 0 && height > 0) (width.toFloat() / height).coerceIn(0.5f, 2f) else 1f
    val w = if (ratio >= 1f) 200.dp else (200 * ratio).dp.coerceAtLeast(110.dp)
    val h = if (ratio >= 1f) (200 / ratio).dp else 200.dp
    Box(
        modifier = Modifier
            .size(w, h)
            .onGloballyPositioned { bounds = it.boundsInWindow() }
            .clip(rememberSquircleShape(12.dp))
            .combinedClickable(onClick = { onClick(bounds) },onLongClick = { onLongClick(bounds) }),
        content = content,
    )
}

private fun formatDuration(seconds: Int): String = "%d:%02d".format(seconds / 60, seconds % 60)

/** Sound wave glyph of a voice bubble: a dot and two arcs; while [playing] the arcs light up in turn. */
@Composable
fun VoiceWave(playing: Boolean, facingStart: Boolean, modifier: Modifier = Modifier) {
    val ink = ZeroTheme.colors.content
    val step = if (playing) {
        val transition = rememberInfiniteTransition(label = "voice")
        val phase by transition.animateFloat(
            initialValue = 0f,
            targetValue = 3f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing)),
            label = "voicePhase",
        )
        phase.toInt().coerceIn(0, 2)
    } else {
        2
    }
    Canvas(modifier.size(width = 16.dp, height = 20.dp).graphicsLayer { scaleX = if (facingStart) -1f else 1f }) {
        val cy = size.height / 2f
        val stroke = 2.dp.toPx()
        val dot = 2.4.dp.toPx()
        val ox = dot
        drawCircle(ink, radius = dot, center = Offset(ox, cy))
        listOf(6.5.dp.toPx(), 12.dp.toPx()).forEachIndexed { i, r ->
            if (i + 1 <= step) {
                drawArc(
                    color = ink,
                    startAngle = -50f,
                    sweepAngle = 100f,
                    useCenter = false,
                    topLeft = Offset(ox - r, cy - r),
                    size = Size(r * 2, r * 2),
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }
    }
}

@Composable
private fun HighlightText(text: String,keyword: String) {
    val accent = ZeroTheme.colors.accent
    val marked = remember(text,keyword,accent) {
        buildAnnotatedString {
            var offset = 0
            if(keyword.isBlank()) append(text)
            else while(offset < text.length) {
                val index = text.indexOf(keyword,offset,ignoreCase = true)
                if(index < 0) { append(text.substring(offset)); break }
                append(text.substring(offset,index))
                withStyle(SpanStyle(background = accent.copy(alpha = 0.25f),fontWeight = FontWeight.Bold)) { append(text.substring(index,index+keyword.length)) }
                offset = index+keyword.length
            }
        }
    }
    BasicText(marked,style = ZeroTheme.typography.body.copy(color = ZeroTheme.colors.content,fontSize = BodySize,lineHeight = BodyLineHeight))
}
