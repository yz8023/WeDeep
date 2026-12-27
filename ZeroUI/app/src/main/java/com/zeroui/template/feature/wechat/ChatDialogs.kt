package com.zeroui.template.feature.wechat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.zeroui.kit.components.DialogButtons
import com.zeroui.kit.components.ManagedDialog
import com.zeroui.kit.components.Text
import com.zeroui.kit.components.TextButton
import com.zeroui.kit.components.TextField
import com.zeroui.kit.theme.ZeroTheme
import com.zeroui.template.wechat.ChatMessage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** One row of the bubble long-press menu. */
class BubbleAction(val label: String, val run: () -> Unit)

/** Floating menu anchored above (or below, when there is no room) the pressed bubble. */
@Composable
fun BubbleActionMenu(bounds: Rect, actions: List<BubbleAction>, onDismiss: () -> Unit) {
    val density = LocalDensity.current
    val gap = with(density) { 6.dp.roundToPx() }
    val provider = remember(bounds, gap) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: androidx.compose.ui.unit.IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val x = (bounds.center.x - popupContentSize.width / 2f).roundToInt()
                    .coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
                val above = bounds.top.roundToInt() - popupContentSize.height - gap
                val y = if (above >= 0) above else bounds.bottom.roundToInt() + gap
                return IntOffset(x, y.coerceAtLeast(0))
            }
        }
    }
    Popup(
        popupPositionProvider = provider,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier
                .width(168.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(ZeroTheme.colors.card)
                .padding(vertical = 4.dp),
        ) {
            actions.forEach { action ->
                Text(
                    action.label,
                    fontSize = 15.sp,
                    color = ZeroTheme.colors.content,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onDismiss()
                            action.run()
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

/** Full original `msg/content` string, selectable and copyable. */
@Composable
fun RawContentDialog(raw: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    ManagedDialog(onDismiss = onDismiss, title = "原文", summary = "数据库中保存的完整 msg/content 字符串") {
        Column {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                item { SelectionContainer { Text(raw, fontSize = 12.sp) } }
            }
            TextButton(
                text = "复制原文",
                onClick = { copyText(context, raw); close(onDismiss) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private const val TimePattern = "yyyy-MM-dd HH:mm:ss"

private fun parseTime(text: String): Long? = runCatching {
    SimpleDateFormat(TimePattern, Locale.getDefault()).apply { isLenient = false }.parse(text.trim())?.time
}.getOrNull()

/** Edits one message's timestamp; the value is written to the edit copy, not to WeChat directly. */
@Composable
fun MessageTimeDialog(m: ChatMessage, onDismiss: () -> Unit, onConfirm: (Long) -> Unit) {
    val formatter = remember { SimpleDateFormat(TimePattern, Locale.getDefault()) }
    var text by remember(m.msgId) { mutableStateOf(formatter.format(Date(m.time))) }
    val parsed = remember(text) { parseTime(text) }
    ManagedDialog(onDismiss = onDismiss, title = "修改消息时间", summary = "原时间 ${formatter.format(Date(m.time))}") {
        Column {
            TextField(
                value = text,
                onValueChange = { text = it },
                label = "时间（$TimePattern）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                if (parsed == null) "时间格式不正确" else "将写入 ${formatter.format(Date(parsed))}",
                fontSize = 12.sp,
                color = ZeroTheme.colors.contentMuted,
                modifier = Modifier.padding(top = 8.dp),
            )
            DialogButtons(
                confirmText = "确定",
                confirmEnabled = parsed != null,
                onConfirm = { parsed?.let { ms -> close { onConfirm(ms) } } },
                onCancel = { close(onDismiss) },
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}

/** Edits the plain text of a text-like message. */
@Composable
fun MessageContentDialog(m: ChatMessage, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    val original = m.content.text
    var text by remember(m.msgId) { mutableStateOf(original) }
    ManagedDialog(onDismiss = onDismiss, title = "编辑内容", summary = "仅改写解析出的文本内容") {
        Column {
            TextField(
                value = text,
                onValueChange = { text = it },
                label = "消息内容",
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            DialogButtons(
                confirmText = "保存",
                confirmEnabled = text.isNotBlank() && text != original,
                onConfirm = { val value = text; close { onConfirm(value) } },
                onCancel = { close(onDismiss) },
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}
