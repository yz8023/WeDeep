package com.zeroui.template.feature.wechat

import top.yukonga.miuix.kmp.icon.extended.ChevronForward
import top.yukonga.miuix.kmp.icon.MiuixIcons
import com.zeroui.kit.components.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.PaddingValues
import com.zeroui.kit.theme.ZeroTheme
import com.zeroui.kit.components.Text
import com.zeroui.kit.components.Card
import com.zeroui.kit.components.SettingIcons
import com.zeroui.kit.components.PreferenceIcon
import com.zeroui.template.wechat.Reason
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import com.zeroui.kit.components.AccentBanner
import com.zeroui.kit.components.ConfirmDialog
import com.zeroui.kit.components.ArrowPreference
import com.zeroui.kit.components.DialogButtons
import com.zeroui.kit.components.ListCard
import com.zeroui.kit.components.Badge
import com.zeroui.kit.components.ManagedDialog
import com.zeroui.kit.components.SectionTitle
import com.zeroui.kit.components.TextField
import com.zeroui.kit.components.ZeroPageFrame
import com.zeroui.template.R
import com.zeroui.template.core.appViewModel
import com.zeroui.template.wechat.AccountMeta
import com.zeroui.template.wechat.ArchivePreview
import com.zeroui.template.wechat.PrepareResult
import com.zeroui.template.wechat.Source
import com.zeroui.template.wechat.WeChatHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AccountRow(val hash: String, val label: String, val meta: AccountMeta?, val size: Long, val ready: Boolean)

data class AccountsUi(
    val accounts: List<AccountRow> = emptyList(),
    val current: String? = null,
    val rootAvailable: Boolean? = null,
    @StringRes val busy: Int? = null,
    @StringRes val notice: Int? = null,
    val instances: List<Pair<Int, Boolean>> = emptyList(),
    val restore: RestoreRequest? = null,
    /** 0 = none, 1 = first confirmation (summary), 2 = final confirmation. */
    val restoreStep: Int = 0,
)

data class RestoreRequest(val uri: Uri, val preview: ArchivePreview)

class AccountsViewModel(private val hub: WeChatHub) : ViewModel() {
    private val local = MutableStateFlow(AccountsUi())
    val ui: StateFlow<AccountsUi> = local.asStateFlow()

    init {
        viewModelScope.launch {
            combine(hub.current, hub.revision) { cur, _ -> cur }.collect { cur ->
                val rows = withContext(Dispatchers.IO) {
                    hub.workspace.visibleAccounts().map { h ->
                        AccountRow(h, hub.label(h), hub.workspace.readMeta(h), hub.workspace.sizeOf(h), hub.workspace.plain(h).isFile)
                    }
                }
                local.update { it.copy(accounts = rows, current = cur) }
            }
        }
    }

    /** Checks root access again; called when the page is shown. */
    fun checkRoot() {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { hub.root.isAvailable() }
            val instances = if (ok) withContext(Dispatchers.IO) { hub.root.discoverInstances() } else emptyList()
            local.update { it.copy(rootAvailable = ok, instances = instances) }
        }
    }

    fun consumeNotice() = local.update { it.copy(notice = null) }

    fun pullFromRoot() {
        viewModelScope.launch {
            val accounts = withContext(Dispatchers.IO) { hub.root.listAccountsWithDatabase() }
            if (accounts.isEmpty()) local.update { it.copy(notice = R.string.wd_root_none) }
            else hub.startRootRead(accounts)
        }
    }

    fun import(uri: Uri) {
        if (local.value.busy != null) return
        local.update { it.copy(busy = R.string.wd_busy_import) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { hub.importer().import(uri) } }
            val imported = result.getOrNull()
            local.update { it.copy(busy = null, notice = if (imported == null || imported.accounts.isEmpty()) R.string.wd_import_failed else null) }
            if (imported != null && imported.accounts.isNotEmpty()) {
                imported.accounts.forEach { h ->
                    hub.workspace.writeMeta((hub.workspace.readMeta(h) ?: AccountMeta(h)).copy(source = Source.Import.name, lastError = "", decryptedAt = 0))
                }
                val first = imported.accounts.first()
                hub.select(first)
                hub.invalidate()
                // Conversation files already carry a readable plain.db; only raw databases need decryption.
                if (!hub.workspace.plain(first).isFile) hub.startPrepare(first, force = true)
            }
        }
    }

    /** Reads an archive and opens the first confirmation; nothing is written yet. */
    fun prepareRestore(uri: Uri) {
        if (local.value.busy != null) return
        local.update { it.copy(busy = R.string.wd_busy_restore_check) }
        viewModelScope.launch {
            val preview = withContext(Dispatchers.IO) { runCatching { hub.restorer().preview(uri) }.getOrNull() }
            local.update {
                it.copy(
                    busy = null,
                    notice = if (preview == null) R.string.wd_restore_invalid else null,
                    restore = preview?.let { p -> RestoreRequest(uri, p) },
                    restoreStep = if (preview != null) 1 else 0,
                )
            }
        }
    }

    fun cancelRestore() = local.update { it.copy(restore = null, restoreStep = 0) }

    fun confirmRestoreSummary() = local.update { it.copy(restoreStep = 2) }

    /** Runs only after both confirmations. Creates a new account; existing accounts are untouched. */
    fun runRestore() {
        val request = local.value.restore ?: return
        if (local.value.busy != null) return
        local.update { it.copy(busy = R.string.wd_busy_restore, restore = null, restoreStep = 0) }
        viewModelScope.launch {
            val id = withContext(Dispatchers.IO) { runCatching { hub.restorer().restore(request.uri) { false } }.getOrNull() }
            local.update { it.copy(busy = null, notice = if (id == null) R.string.wd_restore_failed else null) }
            if (id != null) {
                hub.select(id)
                hub.invalidate()
                // A restored archive without plain.db still needs decryption, as a raw import does.
                if (!hub.workspace.plain(id).isFile) hub.startPrepare(id, force = true)
            }
        }
    }

    fun use(hash: String) {
        hub.select(hash)
        hub.invalidate()
    }

    fun redo(hash: String, uin: String? = null, imei: String? = null) {
        hub.select(hash)
        hub.startPrepare(hash, force = true, manualUin = uin, manualImei = imei)
    }

    fun clear(hash: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { hub.workspace.clearDerived(hash) }
            hub.invalidate()
        }
    }

    fun delete(hash: String) {
        hub.deleteAccount(hash)
    }

    fun report(hash: String): String = hub.service.report(hash)
    fun cancel() = hub.cancelPrepare()
}

internal fun copyToClipboard(context: Context, text: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("diagnostics", text))
    Toast.makeText(context, context.getString(R.string.wd_copied), Toast.LENGTH_SHORT).show()
}

/** Import, root access, credentials and cache management. */
@Composable
fun AccountsScreen(onBack: () -> Unit, onOpenAccount: (String) -> Unit) {
    val vm = appViewModel { AccountsViewModel(wechat) }
    val hub = LocalHub.current
    val ui by vm.ui.collectAsStateWithLifecycle()
    val prep by hub.prepareState.collectAsStateWithLifecycle()
    val dataTask by com.zeroui.template.wechat.DataTaskService.status.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.import(uri) }
    val restorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.prepareRestore(uri) }
    LifecycleResumeEffect(Unit) {
        vm.checkRoot()
        onPauseOrDispose { }
    }

    ui.restore?.let { request ->
        val size = android.text.format.Formatter.formatFileSize(context, request.preview.bytes)
        if (ui.restoreStep == 1) {
            ConfirmDialog(
                title = stringResource(R.string.wd_restore_title),
                message = stringResource(R.string.wd_restore_confirm_msg, request.preview.scope, request.preview.createdText, request.preview.files, size),
                confirmText = stringResource(R.string.wd_restore_continue),
                onDismiss = vm::cancelRestore,
                onConfirm = vm::confirmRestoreSummary,
            )
        } else if (ui.restoreStep == 2) {
            ConfirmDialog(
                title = stringResource(R.string.wd_restore_title),
                message = stringResource(R.string.wd_restore_final_msg),
                confirmText = stringResource(R.string.wd_restore_run),
                onDismiss = vm::cancelRestore,
                onConfirm = vm::runRestore,
            )
        }
    }

    ZeroPageFrame(title = stringResource(R.string.wd_accounts), onBack = onBack) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = padding) {
            if (dataTask.running) item(key = "data-task") {
                ProgressCard(title = "读取与解密 ${dataTask.done}/${dataTask.total}", progress = null,
                    detail = dataTask.phase, cancelText = "取消", onCancel = hub::cancelRootRead)
            }
            if (!dataTask.running && dataTask.failures.isNotEmpty()) item(key = "backup-errors") {
                AccentBanner("任务未完成：${dataTask.failures.joinToString()}；阶段：${dataTask.phase}。原数据库保持原样，可重新点击通过 Root 读取重试", danger = true)
            }
            ui.busy?.let { busy ->
                item(key = "busy") { ProgressCard(title = stringResource(busy), progress = null) }
            }
            if (prep.running) {
                item(key = "prep") { PrepareProgressCard(prep, onCancel = vm::cancel) }
            }
            ui.notice?.let { notice ->
                item(key = "notice") { AccentBanner(stringResource(notice), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), danger = true) }
            }
            (prep.result as? PrepareResult.Failed)?.let { failed ->
                if (!prep.running) {
                    item(key = "failed") { AccentBanner(reasonText(failed.reason), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), danger = failed.reason != Reason.Cancelled) }
                }
            }
            item { SectionTitle(stringResource(R.string.wd_section_source)) }
            if (ui.instances.isNotEmpty()) item(key = "instances") {
                Text(ui.instances.joinToString("\n") { (id, installed) -> "Android 用户 $id：" + if (installed) "微信已安装" else "微信未安装" },
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp), fontSize = 13.sp)
            }
            item {
                ListCard(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    ArrowPreference(
                        title = stringResource(R.string.wd_source_root),
                        summary = when (ui.rootAvailable) {
                            null -> stringResource(R.string.wd_root_checking)
                            true -> stringResource(R.string.wd_root_available)
                            false -> stringResource(R.string.wd_root_unavailable)
                        },
                        startAction = { PreferenceIcon(SettingIcons.tune) },
                        enabled = ui.busy == null && !prep.running && !dataTask.running,
                        onClick = { vm.pullFromRoot() },
                    )
                    ArrowPreference(
                        title = stringResource(R.string.wd_source_import),
                        summary = stringResource(R.string.wd_source_import_sub),
                        startAction = { PreferenceIcon(SettingIcons.importData) },
                        enabled = ui.busy == null && !prep.running && !dataTask.running,
                        onClick = { picker.launch(arrayOf("*/*")) },
                    )
                    ArrowPreference(
                        title = stringResource(R.string.wd_restore_entry),
                        summary = stringResource(R.string.wd_restore_entry_sub),
                        startAction = { PreferenceIcon(SettingIcons.importData) },
                        enabled = ui.busy == null && !prep.running && !dataTask.running,
                        onClick = { restorePicker.launch(arrayOf("application/zip")) },
                    )
                }
            }
            if (ui.accounts.isEmpty()) {
                item(key = "empty") {
                    Text(
                        stringResource(R.string.wd_accounts_empty_hint),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 14.dp),
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = ZeroTheme.colors.contentMuted,
                    )
                }
            } else {
                item { SectionTitle(stringResource(R.string.wd_section_accounts)) }
            }
            items(ui.accounts, key = { it.hash }) { row ->
                AccountHeader(row, current = row.hash == ui.current, onClick = { onOpenAccount(row.hash) })
            }
        }
    }
}

@Composable
internal fun accountSummary(row: AccountRow): String {
    val meta = row.meta
    val identity = meta?.let { "用户 ${it.androidUserId} · ${it.packageName} · ${it.accountHash.ifBlank { row.hash }.take(8)}" }.orEmpty()
    if (!row.ready || meta == null) return "$identity · ${stringResource(R.string.wd_status_not_ready)}"
    val parts = buildList {
        if (meta.messageCount >= 0) add(stringResource(R.string.wd_messages_count, formatCount(meta.messageCount)))
        add(formatBytes(row.size))
    }
    return (listOf(identity) + parts).filter { it.isNotEmpty() }.joinToString(" · ")
}

/** Account card: avatar, name, one-line summary, a marker for the selected account and an arrow when it opens a page. */
@Composable
internal fun AccountHeader(row: AccountRow, current: Boolean, onClick: (() -> Unit)?) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        onClick = onClick,
        showIndication = onClick != null,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(row.label, size = 52.dp, hash = row.hash, username = row.meta?.selfUser?.takeIf { it.isNotBlank() })
            Column(modifier = Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(row.label, fontSize = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    accountSummary(row),
                    fontSize = 13.sp,
                    color = ZeroTheme.colors.contentMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            if (current) Badge(text = stringResource(R.string.wd_current))
            if (onClick != null) {
                Icon(
                    imageVector = MiuixIcons.ChevronForward,
                    contentDescription = null,
                    tint = ZeroTheme.colors.contentMuted,
                    modifier = Modifier.padding(start = 8.dp).size(16.dp),
                )
            }
        }
    }
}

@Composable
internal fun CredentialsDialog(initialUin: String, initialImei: String, onDismiss: () -> Unit, onConfirm: (String, String) -> Unit) {
    var uin by remember { mutableStateOf(initialUin) }
    var imei by remember { mutableStateOf(initialImei) }
    ManagedDialog(onDismiss = onDismiss, title = stringResource(R.string.wd_credentials), summary = stringResource(R.string.wd_credentials_hint)) {
        Column {
            TextField(value = uin, onValueChange = { uin = it }, label = stringResource(R.string.wd_field_uin), singleLine = true, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
            TextField(value = imei, onValueChange = { imei = it }, label = stringResource(R.string.wd_field_imei), singleLine = true, modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp))
            DialogButtons(
                confirmText = stringResource(R.string.wd_redo),
                onConfirm = { close { onConfirm(uin.trim(), imei.trim()) } },
                onCancel = { close(onDismiss) },
            )
        }
    }
}

