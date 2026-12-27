package com.zeroui.template.feature.wechat

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.wedeep.core.contacts.ContactExport
import app.wedeep.core.contacts.ContactExportOptions
import app.wedeep.core.contacts.ContactField
import app.wedeep.core.contacts.ContactFormat
import app.wedeep.core.contacts.ContactRecord
import com.zeroui.kit.components.AccentBanner
import com.zeroui.kit.components.ButtonVariant
import com.zeroui.kit.components.Checkbox
import com.zeroui.kit.components.DropdownPreference
import com.zeroui.kit.components.ListCard
import com.zeroui.kit.components.Text
import com.zeroui.kit.components.TextButton
import com.zeroui.kit.components.TextField
import com.zeroui.kit.components.ZeroPageFrame
import com.zeroui.kit.theme.ZeroTheme
import com.zeroui.template.core.appViewModel
import com.zeroui.template.wechat.GroupMember
import com.zeroui.template.wechat.WeChatHub
import com.zeroui.template.wechat.groupMembers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class GroupMembersUi(
    val loading: Boolean = true,
    val members: List<GroupMember> = emptyList(),
    val running: Boolean = false,
    val message: String = "",
)

/** Reads the member list of one group and writes the selected members to a user-chosen file. */
class GroupMembersViewModel(private val hub: WeChatHub, private val talker: String) : ViewModel() {
    private val accountId = hub.current.value
    private val state = MutableStateFlow(GroupMembersUi())
    val ui = state.asStateFlow()

    init {
        viewModelScope.launch {
            val members = withContext(Dispatchers.IO) {
                accountId?.let { hub.db(it)?.groupMembers(talker) }.orEmpty()
            }
            state.update { it.copy(loading = false, members = members) }
        }
    }

    fun export(uri: Uri, format: ContactFormat, ids: Set<String>, context: Context) {
        val snapshot = state.value
        if (snapshot.running || accountId == null || hub.current.value != accountId) return
        val rows = snapshot.members.filter { it.username in ids }
            .map { ContactRecord(id = it.username, nickname = it.nickname, remark = it.remark, gender = it.gender, region = it.region, signature = it.signature) }
        if (rows.isEmpty()) {
            state.update { it.copy(message = "请至少选择一名成员") }
            return
        }
        state.update { it.copy(running = true, message = "") }
        viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                        ContactExport.write(
                            rows,
                            format,
                            ContactExportOptions(listOf(ContactField.ID, ContactField.NICKNAME, ContactField.REMARK, ContactField.GENDER, ContactField.REGION, ContactField.SIGNATURE, ContactField.KIND), txtHeader = true),
                            out,
                        )
                    }
                }
                state.update { it.copy(running = false, message = "成功导出 ${summary.count} 名成员") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.update {
                    it.copy(running = false, message = "导出失败：${e.javaClass.simpleName} ${e.message.orEmpty().take(120)}")
                }
            }
        }
    }
}

@Composable
fun GroupMembersScreen(talker: String, onBack: () -> Unit) {
    val hub = LocalHub.current
    val hash = remember { hub.current.value }
    val vm = appViewModel(key = "group-members-$hash-$talker") { GroupMembersViewModel(hub, talker) }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var format by remember { mutableStateOf(ContactFormat.TXT) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var initialized by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    LaunchedEffect(ui.loading) {
        if (!ui.loading && !initialized) {
            selected = ui.members.mapTo(linkedSetOf()) { it.username }
            initialized = true
        }
    }
    val visible = remember(ui.members, filter) {
        ui.members.filter { m ->
            listOf(m.name, m.nickname, m.remark, m.username).any { it.contains(filter, ignoreCase = true) }
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { vm.export(it, format, selected, context.applicationContext) }
        }
    }
    val itemModifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)

    ZeroPageFrame(title = "群成员 · ${ui.members.size} 人", onBack = onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item {
                AccentBanner(
                    "导出字段：wxid / chatroom、昵称、备注。已选 ${selected.size} 名，筛选结果 ${visible.size} 名。",
                    itemModifier,
                )
            }
            if (ui.message.isNotEmpty()) item { AccentBanner(ui.message, itemModifier) }
            item {
                ListCard(itemModifier) {
                    DropdownPreference(
                        title = "文件格式",
                        items = ContactFormat.entries.map { it.name },
                        selectedIndex = format.ordinal,
                        onSelectedIndexChange = { format = ContactFormat.entries[it] },
                        enabled = !ui.running,
                    )
                }
            }
            item {
                TextField(
                    value = filter,
                    onValueChange = { filter = it },
                    label = "筛选群昵称 / 备注 / ID",
                    singleLine = true,
                    enabled = !ui.running,
                    modifier = itemModifier.fillMaxWidth(),
                )
            }
            item {
                Row(itemModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(text = "选择筛选结果", enabled = !ui.running, onClick = { selected = visible.mapTo(linkedSetOf()) { it.username } }, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    TextButton(text = "全选", enabled = !ui.running, onClick = { selected = ui.members.mapTo(linkedSetOf()) { it.username } }, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    TextButton(text = "清空", enabled = !ui.running, onClick = { selected = emptySet() }, modifier = Modifier.weight(1f))
                }
            }
            item {
                TextButton(
                    text = if (ui.running) "导出中…" else "保存 ${selected.size} 名成员至文件…",
                    variant = ButtonVariant.Primary,
                    enabled = !ui.running && !ui.loading && selected.isNotEmpty(),
                    modifier = itemModifier.fillMaxWidth(),
                    onClick = {
                        launcher.launch(
                            Intent(Intent.ACTION_CREATE_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType(format.mime)
                                .putExtra(Intent.EXTRA_TITLE, "group-members.${format.extension}"),
                        )
                    },
                )
            }
            if (!ui.loading && ui.members.isEmpty()) {
                item { Text("没有读取到群成员（需要 chatroom 表中的 memberlist）", fontSize = 13.sp, color = ZeroTheme.colors.contentMuted, modifier = itemModifier) }
            }
            items(visible, key = { it.username }) { m ->
                Row(itemModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        state = androidx.compose.ui.state.ToggleableState(m.username in selected),
                        onClick = { selected = if (m.username !in selected) selected + m.username else selected - m.username },
                        enabled = !ui.running,
                    )
                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                        Text(m.name, maxLines = 1)
                        Text(m.username, fontSize = 12.sp, color = ZeroTheme.colors.contentMuted, maxLines = 1)
                    }
                }
            }
        }
    }
}
