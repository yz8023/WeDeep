package com.zeroui.template.feature.wechat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.Alignment
import androidx.compose.runtime.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wedeep.core.model.TimeAdjustment
import com.zeroui.kit.components.*
import com.zeroui.kit.theme.ZeroTheme
import com.zeroui.template.wechat.*
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.*

/** Explicit account-bound draft editor with confirmed root write-back / offline package export. */
@Composable fun ChatEditScreen(talker: String, onBack: () -> Unit) {
    val hub = LocalHub.current
    val account = remember { hub.current.value }
    val current by hub.current.collectAsStateWithLifecycle()
    val coroutine = rememberCoroutineScope()
    val cancelFlag = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    var busy by remember { mutableStateOf(false) }
    var invalidated by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf<List<EditRow>>(emptyList()) }
    var loaded by remember { mutableIntStateOf(200) }
    var history by remember { mutableStateOf<List<EditOperation>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var mode by remember { mutableIntStateOf(if(talker.isBlank()) 2 else 0) }
    var absolute by remember { mutableStateOf(false) }
    var absTime by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var offsets by remember { mutableStateOf(List(6) { 0L }) }
    var draftConflict by remember { mutableStateOf(false) }
    var discardConfirm by remember { mutableStateOf(false) }
    val zoneOptions = remember { listOf(TimeZone.getDefault().id, "Asia/Shanghai", "UTC", "Asia/Tokyo", "Asia/Singapore", "Europe/London", "America/New_York", "America/Los_Angeles").distinct() }
    var zone by remember { mutableStateOf(TimeZone.getDefault().id) }
    var preview by remember { mutableStateOf<TimeEditPreview?>(null) }
    var showPreview by remember { mutableStateOf(false) }
    var restoreRequest by remember { mutableStateOf<String?>(null) }
    var includeSelected by remember { mutableStateOf(false) }
    var writeConfirm by remember { mutableStateOf(false) }
    var issues by remember { mutableStateOf<List<ChatEditorRepository.TimeIssue>>(emptyList()) }
    var checked by remember { mutableStateOf(false) }
    val active = account != null && !invalidated && current == account
    val isRootAccount = account?.let { hub.workspace.readMeta(it)?.source == Source.Root.name } ?: false
    val hasEdits = history.any { (it.kind == "EDIT" || it.kind == "SEND") && it.remaining > 0 }
    val itemModifier = Modifier.padding(horizontal=12.dp,vertical=4.dp)
    fun cancelled() = cancelFlag.get() || invalidated || hub.current.value != account
    fun scope(): EditScope = when(mode) {
        0 -> EditScope(talker = talker.takeIf { it.isNotBlank() })
        1 -> EditScope(talker = talker.takeIf { it.isNotBlank() },messageIds = selected)
        else -> EditScope()
    }
    fun formatter() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",Locale.ROOT).apply {
        isLenient=false; timeZone=TimeZone.getTimeZone(zone)
    }
    fun time(ms: Long): String = formatter().format(Date(ms))
    fun stepAbsolute(field: Int, delta: Int) {
        val cal = Calendar.getInstance(TimeZone.getTimeZone(zone)).apply { timeInMillis = absTime }
        cal.add(field, delta)
        absTime = cal.timeInMillis
    }
    fun adjustment(): TimeAdjustment {
        require(zone in TimeZone.getAvailableIDs()) { "请输入有效 IANA 时区" }
        if(absolute) return TimeAdjustment(absoluteMs=absTime)
        val v=offsets
        require(v.take(3).all { it in Int.MIN_VALUE..Int.MAX_VALUE }) { "日历偏移超限" }
        return TimeAdjustment(v[0].toInt(),v[1].toInt(),v[2].toInt(),v[3],v[4],v[5])
    }
    fun run(completed: () -> Unit = {}, action: () -> String) {
        if(!active || busy) return
        cancelFlag.set(false); busy=true; message=""
        coroutine.launch {
            try {
                val notice=withContext(Dispatchers.IO) { action() }
                if(!cancelled()) {
                    val data=withContext(Dispatchers.IO) { buildList { for(offset in 0 until loaded step 200) addAll(hub.editorRepo.rows(account!!,EditScope(talker.takeIf { it.isNotBlank() }),200,offset)) } to hub.editorRepo.history(account) }
                    if(!cancelled()) { rows=data.first; history=data.second; message=notice; completed() }
                }
            } catch(e: Exception) {
                val text = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                draftConflict = draftConflict || text.contains("Baseline replaced")
                message = text.take(240)
            }
            finally { busy=false }
        }
    }
    LaunchedEffect(current) { if(current != account) { invalidated=true; preview=null; showPreview=false; rows=emptyList(); history=emptyList(); message="账号已切换，请返回后重新进入编辑" } }
    LaunchedEffect(Unit) { run { "副本就绪；浏览页面仍读取原始解密副本，编辑结果先写入 draft.db，再从下方写回微信或生成离线安装包" } }
    LaunchedEffect(mode,selected,absolute,absTime,offsets,zone) { preview=null; showPreview=false }
    DisposableEffect(Unit) { onDispose { cancelFlag.set(true); invalidated=true } }
    if(showPreview && preview != null) {
        val p=preview!!
        ManagedDialog(onDismiss={ if(!busy) showPreview=false },title="确认时间修改",summary="${p.scope} · ${p.count} 条 · 实际变化 ${p.changed} 条 · ${p.zone}") {
            Column {
                Text("修改前：${time(p.beforeMin)} — ${time(p.beforeMax)}")
                Text("修改后：${time(p.afterMin)} — ${time(p.afterMax)}")
                p.samples.forEach { Text("#${it.msgId}\n${time(it.before)} → ${time(it.after)}",Modifier.padding(vertical=4.dp)) }
                Text("仅调整 draft.db 时间与会话时间摘要；正文、原始副本与微信原库保持原样。预览有效期 15 分钟。")
                TextButton(text="确认应用 ${p.changed} 条",enabled=active && !busy && p.changed>0,onClick={
                    showPreview=false; preview=null
                    run { hub.editorRepo.apply(p,::cancelled); "已应用 ${p.changed} 条至编辑副本" }
                })
            }
        }
    }
    if(restoreRequest != null) {
        val request=restoreRequest!!
        ManagedDialog(onDismiss={ restoreRequest=null },title="确认恢复原值",summary=if(includeSelected) "恢复已选消息 ${selected.size} 条的历史编辑" else if(request == "ALL") "倒序撤销全部有效编辑" else "撤销该次操作仍有效的修改") {
            Column {
                Text("逐条核对当前记录与日志。发现缺失或后续改动时整批回滚，保留当前状态；副本之外的数据保持原样。")
                TextButton(text="确认恢复",enabled=active && !busy,onClick={
                    restoreRequest=null; preview=null
                    val ids=if(includeSelected) selected.toSet() else null
                    run { val count=hub.editorRepo.restore(account!!,request.takeUnless { it=="ALL" },ids,::cancelled); "已恢复 $count 条修改" }
                })
            }
        }
    }
    if(writeConfirm) {
        ManagedDialog(onDismiss={ writeConfirm=false },title="确认写回微信",summary="把编辑副本重新加密后写入微信的 EnMicroMsg.db") {
            Column {
                Text("将强制停止微信并备份当前数据库为 .wedeep-<时间戳>，安装后按 SHA-256 校验；不一致会自动还原备份。写入成功后会重新读取该账号刷新本地副本。")
                TextButton(text="确认写回微信",enabled=active && !busy && isRootAccount && hasEdits,onClick={
                    writeConfirm=false; preview=null
                    run {
                        val r=hub.liveWriter.install(account!!,::cancelled) { phase, done, total -> message="$phase $done/$total" }
                        if(r.refreshed) "已写入微信（备份后缀 .wedeep-${r.stamp}），本地副本已刷新" else "已写入微信（备份后缀 .wedeep-${r.stamp}），本地副本刷新未完成，请重新读取该账号"
                    }
                })
            }
        }
    }
    if(discardConfirm) {
        ManagedDialog(onDismiss={ discardConfirm=false },title="放弃草稿",summary="草稿中未写回微信的时间修改将被清除，并基于当前原始副本重新生成草稿。") {
            Column {
                TextButton(text="确认放弃并重建",enabled=active && !busy,onClick={
                    discardConfirm=false; draftConflict=false; preview=null
                    run { hub.editorRepo.discardDraft(account!!); "草稿已基于当前原始副本重建，可重新检测" }
                })
            }
        }
    }
    ZeroPageFrame(title="聊天时间编辑 · 副本",onBack=onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize(),contentPadding=padding) {
            item { AccentBanner("账号 · ${account?.takeLast(12).orEmpty()}\n" + if(isRootAccount) "编辑只作用于编辑副本，写回微信前不会改动原库。" else "当前账号不是通过 root 读取的，无法直接写回微信，可生成离线安装包。",itemModifier) }
            if(message.isNotEmpty()) item { AccentBanner(message,itemModifier,danger=invalidated) }
            if(busy) item { ProgressCard("正在处理编辑副本…",null,cancelText="取消",onCancel={ cancelFlag.set(true) }) }

            item { SectionTitle("异常时间修复") }
            item { Text("找出时间明显不对的消息（如晚于当前时间、早于 2009 年，或曾被修改未还原），并把它们放回会话中应在的位置。",itemModifier,fontSize=13.sp,color=ZeroTheme.colors.contentMuted) }
            item { Row(itemModifier.fillMaxWidth()) {
                TextButton(text="检测",enabled=active && !busy,onClick={
                    var found: List<ChatEditorRepository.TimeIssue> = emptyList()
                    run(completed={ issues=found; checked=true }) { found=hub.editorRepo.detectTimeIssues(account!!,EditScope(talker.takeIf { it.isNotBlank() }),::cancelled); "检测完成：异常 ${found.size} 条" }
                },modifier=Modifier.weight(1f))
                if(issues.isNotEmpty()) TextButton(text="修复 ${issues.size} 条",variant=ButtonVariant.Primary,enabled=active && !busy,onClick={
                    val list=issues
                    run(completed={ issues=emptyList() }) { val n=hub.editorRepo.repairTimeIssues(account!!,list,::cancelled); "已修复 $n 条（编辑副本，可在下方恢复）" }
                },modifier=Modifier.weight(1f))
            } }
            if(checked && issues.isEmpty()) item { Text("未发现异常时间",itemModifier,fontSize=13.sp) }
            items(issues,key={ "issue-${it.msgId}" }) { issue -> IssueCard(issue, time = ::time, modifier = itemModifier) }
            if(draftConflict) item { AccentBanner("原始副本已重新读取，草稿与之不一致。可放弃草稿（会清除未写回的时间修改）后重建。",itemModifier,danger=true) }
            if(draftConflict) item { TextButton(text="放弃草稿并重建…",enabled=active && !busy,onClick={ discardConfirm=true },modifier=itemModifier.fillMaxWidth()) }

            item { SectionTitle("手动调整时间") }
            item { Text("修改范围",itemModifier,fontSize=13.sp,color=ZeroTheme.colors.contentMuted) }
            item { Row(itemModifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf("当前会话","勾选消息","全部账号").forEachIndexed { index, label ->
                    Chip(label,selected=mode==index,enabled=active && !busy && !(index!=2 && talker.isBlank()) && !(index==1 && selected.isEmpty())) { mode=index }
                }
            } }
            item { Text("调整方式",itemModifier,fontSize=13.sp,color=ZeroTheme.colors.contentMuted) }
            item { Row(itemModifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Chip("按偏移",selected=!absolute,enabled=active && !busy) { absolute=false }
                Chip("设为指定时间",selected=absolute,enabled=active && !busy) { absolute=true }
            } }
            item { DropdownPreference(title="时区",items=zoneOptions,selectedIndex=zoneOptions.indexOf(zone).coerceAtLeast(0),onSelectedIndexChange={ zone=zoneOptions[it] },enabled=active && !busy) }
            if(absolute) item { AbsoluteTimePicker(absTime,time=::time,enabled=active && !busy,onStep={ f,d -> stepAbsolute(f,d) },modifier=itemModifier.fillMaxWidth()) }
            else item { OffsetPicker(values=offsets,enabled=active && !busy,onChange={ offsets=it },modifier=itemModifier.fillMaxWidth()) }
            item { TextButton(text="生成预览",enabled=active && !busy,onClick={
                try {
                    val s=scope(); val a=adjustment(); val z=zone
                    var prepared: TimeEditPreview? = null
                    run(completed={ preview=prepared }) { val p=hub.editorRepo.preview(account!!,s,a,z,::cancelled); prepared=p; "预览已生成：${p.count} 条，变化 ${p.changed} 条" }
                } catch(e: Exception) { message=e.message.orEmpty() }
            },modifier=itemModifier.fillMaxWidth()) }
            if(preview != null) item { TextButton(text="查看预览并确认",variant=ButtonVariant.Primary,enabled=active && !busy,onClick={ showPreview=true },modifier=itemModifier.fillMaxWidth()) }

            item { SectionTitle("消息选择 · 当前会话已加载 ${rows.size} 条（时间 / msgId 稳定排序）") }
            items(rows,key={ "message-${it.msgId}" }) { row -> Row(itemModifier.fillMaxWidth()) {
                Checkbox(state=ToggleableState(row.msgId in selected),enabled=active && !busy,onClick={ selected=if(row.msgId in selected) selected-row.msgId else selected+row.msgId })
                Column(Modifier.weight(1f).padding(8.dp)) {
                    Text("${time(row.time)}",fontSize=13.sp)
                    Text("${messageKindName(row.type)} · #${row.msgId}",fontSize=12.sp,color=ZeroTheme.colors.contentMuted)
                }
            } }
            item { Row(itemModifier) {
                TextButton(text="继续加载 200 条",enabled=active && !busy && rows.size>=loaded,onClick={ loaded+=200; run { "消息列表已更新" } })
                TextButton(text="清空勾选",enabled=active && !busy,onClick={ selected=emptySet() })
            } }
            item { Row(itemModifier) {
                TextButton(text="恢复勾选消息",enabled=active && !busy && selected.isNotEmpty(),onClick={ includeSelected=true; restoreRequest="ALL" })
                TextButton(text="恢复全部编辑",enabled=active && !busy && history.any { (it.kind=="EDIT" || it.kind=="SEND") && it.remaining>0 },onClick={ includeSelected=false; restoreRequest="ALL" })
            } }
            item { SectionTitle("持久操作记录 · 最近 50 次") }
            items(history.take(50),key={ "op-${it.id}" }) { op -> Column(itemModifier) {
                Text("${op.kind} · ${time(op.createdAt)} · ${op.count} 条 · 待恢复 ${op.remaining}")
                if((op.kind=="EDIT" || op.kind=="SEND") && op.remaining>0) TextButton(text="恢复此操作",enabled=active && !busy,onClick={ includeSelected=false; restoreRequest=op.id })
            } }
            item { SectionTitle("写回微信") }
            item { Text(if(isRootAccount) "重新加密编辑副本并通过 root 写入微信数据库；写入前备份、写入后校验，失败自动还原。" else "当前账号不是通过 root 读取的，无法直接写入微信；可生成离线安装包，拷贝到设备后以 root 运行 install.sh。",itemModifier) }
            item { Row(itemModifier) {
                TextButton(text="写回微信",enabled=active && !busy && isRootAccount && hasEdits,onClick={ writeConfirm=true })
                TextButton(text="生成离线安装包",enabled=active && !busy && hasEdits,onClick={
                    run {
                        val r=hub.liveWriter.createPackage(account!!,::cancelled) { phase, done, total -> message="$phase $done/$total" }
                        "离线安装包已生成：${r.directory.absolutePath}"
                    }
                })
            } }
        }
    }
}

private val OffsetNames = listOf("年", "月", "日", "时", "分", "秒")
private val OffsetLimits = listOf(50L, 120L, 366L, 999L, 999L, 999L)

private fun messageKindName(type: Int): String = when(type) {
    1 -> "文本"; 3 -> "图片"; 34 -> "语音"; 43 -> "视频"; 47 -> "表情"
    48 -> "位置"; 49 -> "链接/文件"; 10000 -> "系统消息"; else -> "消息类型 $type"
}

/** A compact selectable pill. */
@Composable private fun Chip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val bg = if(selected) ZeroTheme.colors.accent else ZeroTheme.colors.card
    val fg = if(selected) ZeroTheme.colors.onAccent else ZeroTheme.colors.content
    Box(
        Modifier.clip(RoundedCornerShape(50)).background(bg)
            .clickable(enabled=enabled,onClick=onClick)
            .padding(horizontal=14.dp,vertical=8.dp),
        contentAlignment=Alignment.Center,
    ) { Text(label,fontSize=14.sp,color=fg) }
}

/** Round −/+ stepper button used by the time pickers. */
@Composable private fun StepButton(glyph: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(40.dp).clip(RoundedCornerShape(50)).background(if(enabled) ZeroTheme.colors.card else ZeroTheme.colors.page)
            .clickable(enabled=enabled,onClick=onClick),
        contentAlignment=Alignment.Center,
    ) { Text(glyph,fontSize=20.sp,color=if(enabled) ZeroTheme.colors.content else ZeroTheme.colors.contentMuted) }
}

/** One issue: where the message is now and where it will be placed. */
@Composable private fun IssueCard(issue: ChatEditorRepository.TimeIssue, time: (Long) -> String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(ZeroTheme.colors.card).padding(12.dp)) {
        Text(issue.reason,fontSize=13.sp,color=ZeroTheme.colors.accent)
        Spacer(Modifier.height(6.dp))
        Text("现在  ${time(issue.current)}",fontSize=14.sp)
        Text("移至  ${issue.suggested?.let { time(it) } ?: "无建议"}",fontSize=14.sp,color=ZeroTheme.colors.contentMuted)
        Text("消息 #${issue.msgId}",fontSize=12.sp,color=ZeroTheme.colors.contentMuted,modifier=Modifier.padding(top=4.dp))
    }
}

/** Absolute time set with −/+ steppers for year, month, day, hour and minute. */
@Composable private fun AbsoluteTimePicker(valueMs: Long, time: (Long) -> String, enabled: Boolean, onStep: (Int, Int) -> Unit, modifier: Modifier = Modifier) {
    val fields = listOf("年" to Calendar.YEAR, "月" to Calendar.MONTH, "日" to Calendar.DAY_OF_MONTH, "时" to Calendar.HOUR_OF_DAY, "分" to Calendar.MINUTE)
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(ZeroTheme.colors.card).padding(12.dp)) {
        Text("目标时间  ${time(valueMs).dropLast(4)}",fontSize=15.sp,modifier=Modifier.padding(bottom=8.dp))
        fields.forEach { (label,field) ->
            Row(Modifier.fillMaxWidth().padding(vertical=3.dp),verticalAlignment=Alignment.CenterVertically) {
                Text(label,fontSize=15.sp,modifier=Modifier.width(32.dp))
                Spacer(Modifier.weight(1f))
                StepButton("−",enabled) { onStep(field,-1) }
                Spacer(Modifier.width(12.dp))
                StepButton("+",enabled) { onStep(field,1) }
            }
        }
    }
}

/** Calendar and elapsed offsets as a stepper panel with a one-tap reset; no text entry. */
@Composable private fun OffsetPicker(values: List<Long>, enabled: Boolean, onChange: (List<Long>) -> Unit, modifier: Modifier = Modifier) {
    fun shift(index: Int, delta: Long) {
        val next = values.toMutableList()
        next[index] = (next[index] + delta).coerceIn(-OffsetLimits[index], OffsetLimits[index])
        onChange(next)
    }
    val summary = values.indices.filter { values[it] != 0L }.joinToString("  ") {
        (if (values[it] > 0) "+" else "") + values[it] + OffsetNames[it]
    }.ifEmpty { "不偏移" }
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(ZeroTheme.colors.card).padding(12.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("偏移：$summary",fontSize=15.sp,modifier=Modifier.weight(1f))
            TextButton(text="清零",enabled=enabled && values.any { it != 0L },onClick={ onChange(List(6) { 0L }) })
        }
        Spacer(Modifier.height(8.dp))
        OffsetNames.forEachIndexed { index, name ->
            Row(Modifier.fillMaxWidth().padding(vertical=3.dp),verticalAlignment=Alignment.CenterVertically) {
                Text(name,fontSize=15.sp,modifier=Modifier.width(32.dp))
                Spacer(Modifier.weight(1f))
                StepButton("−",enabled && values[index] > -OffsetLimits[index]) { shift(index,-1L) }
                Text((if (values[index] > 0) "+" else "") + values[index].toString(),fontSize=16.sp,textAlign=TextAlign.Center,modifier=Modifier.width(72.dp))
                StepButton("+",enabled && values[index] < OffsetLimits[index]) { shift(index,1L) }
            }
        }
        Text("年、月按日历计算；日为日历日；时、分、秒为经过时长。",fontSize=12.sp,color=ZeroTheme.colors.contentMuted,modifier=Modifier.padding(top=6.dp))
    }
}
