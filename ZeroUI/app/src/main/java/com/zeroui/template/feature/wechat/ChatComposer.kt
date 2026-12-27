package com.zeroui.template.feature.wechat

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zeroui.kit.components.HorizontalDivider
import com.zeroui.kit.components.Icon
import com.zeroui.kit.components.IconButton
import com.zeroui.kit.components.Text
import com.zeroui.kit.components.TextButton
import com.zeroui.kit.components.TextField
import com.zeroui.kit.theme.ZeroTheme
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Add
import top.yukonga.miuix.kmp.icon.extended.Mic

private enum class ComposerPanel { None, Emoji, More, Voice }

private val EmojiChoices = listOf(
    "😀", "😁", "😂", "🤣", "😊", "😍", "😘", "😎",
    "🤔", "😅", "😭", "😡", "🥺", "😴", "🙄", "😏",
    "👍", "👎", "👏", "🙏", "💪", "🤝", "👌", "✌️",
    "❤️", "💔", "🔥", "✨", "🎉", "🌹", "🍀", "☕",
    "🎂", "🌙", "☀️", "🌧️", "🐶", "🐱", "🍎", "🚗",
)

private val MoreChoices = listOf(
    "相册" to "🖼️", "拍摄" to "📷", "视频通话" to "📹", "位置" to "📍",
    "红包" to "🧧", "礼物" to "🎁", "转账" to "💸", "语音输入" to "🎙️",
)

/**
 * Bottom composer in the WeChat layout: voice toggle, input, emoji, and a plus panel.
 * Text is written into the edit copy; media, voice and call actions are not wired yet and only report that.
 */
@Composable
fun ChatComposer(modifier: Modifier = Modifier, onSend: (String) -> Unit = {}) {
    val context = LocalContext.current
    var panel by remember { mutableStateOf(ComposerPanel.None) }
    var text by remember { mutableStateOf("") }
    fun notReady() = Toast.makeText(context, "该功能暂未开放，目前支持文字消息", Toast.LENGTH_SHORT).show()

    Column(modifier.fillMaxWidth().imePadding()) {
        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().background(ZeroTheme.colors.page).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = { panel = if (panel == ComposerPanel.Voice) ComposerPanel.None else ComposerPanel.Voice },
            ) {
                Icon(MiuixIcons.Mic, contentDescription = "语音", tint = ZeroTheme.colors.content)
            }
            if (panel == ComposerPanel.Voice) {
                TextButton(
                    text = "按住说话",
                    onClick = { notReady() },
                    modifier = Modifier.weight(1f),
                )
            } else {
                TextField(
                    value = text,
                    onValueChange = { text = it },
                    label = "输入消息",
                    useLabelAsPlaceholder = true,
                    maxLines = 4,
                    modifier = Modifier.weight(1f),
                )
            }
            IconButton(
                onClick = { panel = if (panel == ComposerPanel.Emoji) ComposerPanel.None else ComposerPanel.Emoji },
            ) {
                Text("☺", fontSize = 22.sp, color = ZeroTheme.colors.content)
            }
            if (text.isBlank()) {
                IconButton(
                    onClick = { panel = if (panel == ComposerPanel.More) ComposerPanel.None else ComposerPanel.More },
                ) {
                    Icon(MiuixIcons.Add, contentDescription = "更多", tint = ZeroTheme.colors.content)
                }
            } else {
                TextButton(text = "发送", onClick = { onSend(text); text = "" })
            }
        }
        when (panel) {
            ComposerPanel.Emoji -> EmojiPanel(onPick = { text += it })
            ComposerPanel.More -> MorePanel(onPick = { notReady() })
            else -> Unit
        }
    }
}

@Composable
private fun EmojiPanel(onPick: (String) -> Unit) {
    Column(
        Modifier.fillMaxWidth().height(230.dp).background(ZeroTheme.colors.page)
            .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        EmojiChoices.chunked(8).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                row.forEach { emoji ->
                    Box(
                        Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).clickable { onPick(emoji) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(emoji, fontSize = 24.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun MorePanel(onPick: (String) -> Unit) {
    Column(
        Modifier.fillMaxWidth().height(230.dp).background(ZeroTheme.colors.page).padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
        MoreChoices.chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                row.forEach { (label, glyph) ->
                    Column(
                        Modifier.width(72.dp).clickable { onPick(label) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)).background(ZeroTheme.colors.card),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(glyph, fontSize = 26.sp)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(label, fontSize = 12.sp, color = ZeroTheme.colors.contentMuted)
                    }
                }
            }
        }
    }
}
