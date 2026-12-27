package com.zeroui.template.feature.wechat

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.wedeep.core.contacts.*
import com.zeroui.kit.components.*
import com.zeroui.template.core.appViewModel
import com.zeroui.template.wechat.WeChatHub
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

data class ContactExportUi(val loading: Boolean = true, val rows: List<ContactRecord> = emptyList(), val running: Boolean = false,
                           val done: Int = 0, val total: Int = 0, val message: String = "", val invalidated: Boolean = false)
class ContactExportViewModel(private val hub: WeChatHub, private val accountId: String, private val groups: Boolean) : ViewModel() {
    private val state = MutableStateFlow(ContactExportUi())
    val ui = state.asStateFlow()
    private var job: Job? = null
    @Volatile private var cancellation = false
    init {
        viewModelScope.launch {
            val rows = withContext(Dispatchers.IO) {
                val meta = hub.workspace.readMeta(accountId)
                hub.db(accountId)?.contacts(meta?.selfUser)?.filter { it.isGroup == groups }?.map { contact ->
                    ContactRecord(contact.username, contact.nickname, contact.remark, contact.alias, contact.isGroup)
                }.orEmpty()
            }
            state.update { it.copy(loading = false, rows = if (it.invalidated) emptyList() else rows) }
        }
        viewModelScope.launch {
            hub.current.collect { current ->
                if (current != accountId) { cancellation = true; state.update { it.copy(invalidated = true, message = "账号已切换，请返回重新选择导出范围") } }
            }
        }
    }
    fun saveTemplate(fields: List<ContactField>, format: ContactFormat, header: Boolean) {
        val dir = File(hub.workspace.dir(accountId), "export-templates").apply { mkdirs() }
        val json = buildJsonObject {
            put("fields", JsonArray(fields.map { JsonPrimitive(it.name) })); put("format", format.name); put("txt_header", header)
        }
        File(dir, if (groups) "groups.json" else "contacts.json").writeText(json.toString())
        state.update { it.copy(message = "字段模板已保存，仅用于当前账号") }
    }
    fun template(): Triple<List<ContactField>, ContactFormat, Boolean>? = runCatching {
        val f = File(hub.workspace.dir(accountId), "export-templates/${if(groups) "groups" else "contacts"}.json")
        val json = Json.parseToJsonElement(f.readText()).jsonObject
        Triple(json.getValue("fields").jsonArray.map { ContactField.valueOf(it.jsonPrimitive.content) },
            ContactFormat.valueOf(json.getValue("format").jsonPrimitive.content), json.getValue("txt_header").jsonPrimitive.boolean)
    }.getOrNull()
    fun start(uri: Uri, format: ContactFormat, fields: List<ContactField>, ids: Set<String>, header: Boolean, context: android.content.Context) {
        if (state.value.running || state.value.invalidated || hub.current.value != accountId) return
        val selected = state.value.rows.filter { it.id in ids }
        if (selected.isEmpty() || fields.isEmpty()) { state.update { it.copy(message = "请至少选择一条记录和一个字段") }; return }
        cancellation = false
        state.update { it.copy(running = true, done = 0, total = selected.size, message = "") }
        job = viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val temp = File(hub.workspace.base, "export-staging/${UUID.randomUUID()}.${format.extension}").apply { parentFile.mkdirs() }
                try {
                    val summary = temp.outputStream().buffered().use { out ->
                        ContactExport.write(selected, format, ContactExportOptions(fields.toList(), header), out,
                            cancelled = { cancellation || hub.current.value != accountId }, progress = { done, total -> state.update { it.copy(done = done, total = total) } })
                    }
                    if (cancellation || hub.current.value != accountId) throw CancellationException("cancelled")
                    context.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                        temp.inputStream().use { input ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                if (cancellation || hub.current.value != accountId) throw CancellationException("cancelled")
                                val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n)
                            }
                        }
                    }
                    val missing = summary.missing.filterValues { it > 0 }.entries.joinToString { "${it.key}=${it.value}" }
                    state.update { it.copy(running = false, message = "成功导出 ${summary.count} 条；空字段数量：${missing.ifEmpty { "0" }}") }
                } catch (e: Exception) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                    val detail = if (e is CancellationException) "已取消，临时文件已清理" else "导出失败：${e.javaClass.simpleName} ${e.message.orEmpty().take(120)}；请检查空间、权限及字段长度"
                    state.update { it.copy(running = false, message = detail) }
                } finally { temp.delete() }
            }
        }
    }
    fun cancel() { cancellation = true }
    override fun onCleared() { cancellation = true; super.onCleared() }
}

/** Account ID is captured in the route/screen and checked again before any export. */
@Composable fun ContactExportScreen(accountId: String, groups: Boolean, onBack: () -> Unit) {
    val vm = appViewModel(key = "contacts-export-$accountId-$groups") { ContactExportViewModel(wechat, accountId, groups) }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var fields by remember(accountId, groups) { mutableStateOf(listOf(ContactField.ID)) }
    var format by remember(accountId, groups) { mutableStateOf(ContactFormat.TXT) }
    var header by remember(accountId, groups) { mutableStateOf(false) }
    var filter by remember(accountId, groups) { mutableStateOf("") }
    var selected by remember(accountId, groups) { mutableStateOf<Set<String>>(emptySet()) }
    var initialized by remember(accountId, groups) { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }
    LaunchedEffect(ui.loading) {
        if (!ui.loading && !initialized) {
            selected = ui.rows.mapTo(linkedSetOf()) { it.id }; initialized = true
            vm.template()?.let { fields = it.first; format = it.second; header = it.third }
        }
    }
    val visible = remember(ui.rows, filter) { ui.rows.filter { row -> listOf(row.id,row.nickname,row.remark,row.wechatId).any { it.contains(filter, ignoreCase = true) } } }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) result.data?.data?.let { vm.start(it, format, fields, selected, header, context.applicationContext) }
    }
    val itemModifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
    if (showPreview) ManagedDialog(onDismiss = { showPreview = false }, title = "导出预览", summary = "前 5 条 · 字段顺序与实际文件一致") {
        LazyColumn(Modifier.heightIn(max = 440.dp)) {
            item { Text(fields.joinToString(" | ") { it.key }) }
            items(ui.rows.filter { it.id in selected }.take(5)) { row -> Text(fields.joinToString(" | ") { row.value(it) }, modifier = Modifier.padding(vertical = 8.dp)) }
            item { Text("缺少可靠来源的添加时间、实名尾字保持为空。显示占位不会替换导出原文。") }
        }
    }
    ZeroPageFrame(title = if(groups) "导出群聊 chatroom" else "导出联系人 wxid", onBack = onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item { AccentBanner("账号已固定 · 共 ${ui.rows.size} 条，筛选 ${visible.size} 条，已选 ${selected.size} 条。添加时间与实名尾字仅输出可靠来源，当前未确认来源时为空。", itemModifier) }
            if (ui.message.isNotEmpty()) item { AccentBanner(ui.message, itemModifier, danger = ui.invalidated) }
            item {
                ListCard(itemModifier) {
                    DropdownPreference(title = "文件格式", items = ContactFormat.entries.map { it.name }, selectedIndex = format.ordinal,
                        onSelectedIndexChange = { format = ContactFormat.entries[it] }, enabled = !ui.running)
                    SwitchPreference(title = "TXT 包含字段名标题", checked = header, onCheckedChange = { header = it }, enabled = !ui.running)
                }
            }
            item { SectionTitle("字段选择与顺序") }
            items(ContactField.entries, key = { "field-${it.name}" }) { field ->
                Row(itemModifier.fillMaxWidth()) {
                    Checkbox(state = androidx.compose.ui.state.ToggleableState(field in fields), onClick = { fields = if (field !in fields) fields + field else fields - field }, enabled = !ui.running)
                    Text(field.label, modifier = Modifier.weight(1f).padding(8.dp))
                    if (field in fields) {
                        TextButton(text = "↑", enabled = fields.indexOf(field) > 0 && !ui.running, onClick = {
                            val copy = fields.toMutableList(); val n = copy.indexOf(field); java.util.Collections.swap(copy,n,n-1); fields = copy
                        })
                        TextButton(text = "↓", enabled = fields.indexOf(field) < fields.lastIndex && !ui.running, onClick = {
                            val copy = fields.toMutableList(); val n = copy.indexOf(field); java.util.Collections.swap(copy,n,n+1); fields = copy
                        })
                    }
                }
            }
            item { Text("当前顺序：${fields.joinToString(" → ") { it.label }}", itemModifier) }
            item { Row(itemModifier) {
                TextButton(text = "保存字段模板", enabled = fields.isNotEmpty() && !ui.running, onClick = { vm.saveTemplate(fields,format,header) })
                TextButton(text = "预览", enabled = fields.isNotEmpty(), onClick = { showPreview = true })
            } }
            item { TextField(value = filter, onValueChange = { filter = it }, label = "筛选昵称 / 备注 / 微信号 / ID", modifier = itemModifier.fillMaxWidth(), enabled = !ui.running) }
            item { Row(itemModifier) {
                TextButton(text = "选择筛选结果", enabled = !ui.running, onClick = { selected = visible.mapTo(linkedSetOf()) { it.id } })
                TextButton(text = "全选", enabled = !ui.running, onClick = { selected = ui.rows.mapTo(linkedSetOf()) { it.id } })
                TextButton(text = "清空", enabled = !ui.running, onClick = { selected = emptySet() })
            } }
            if (ui.running) item { ProgressCard(title = "导出 ${ui.done}/${ui.total}", progress = ui.done.toFloat()/ui.total.coerceAtLeast(1), cancelText = "取消", onCancel = vm::cancel) }
            else item { TextButton(text = "保存 ${selected.size} 条至文件…", enabled = !ui.invalidated && selected.isNotEmpty() && fields.isNotEmpty(), variant = ButtonVariant.Primary,
                modifier = itemModifier.fillMaxWidth(), onClick = {
                    launcher.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(format.mime)
                        .putExtra(Intent.EXTRA_TITLE, "${if(groups) "chatrooms" else "contacts"}.${format.extension}"))
                }) }
            items(visible, key = { "record-${it.id}" }) { row ->
                Row(itemModifier.fillMaxWidth()) {
                    Checkbox(state = androidx.compose.ui.state.ToggleableState(row.id in selected), onClick = { selected = if(row.id !in selected) selected + row.id else selected - row.id }, enabled = !ui.running)
                    Column(Modifier.weight(1f).padding(8.dp)) {
                        Text(app.wedeep.core.model.DisplayNames.preferred(row.remark,row.nickname,row.id), maxLines = 1)
                        Text(row.id, maxLines = 1)
                    }
                }
            }
        }
    }
}
