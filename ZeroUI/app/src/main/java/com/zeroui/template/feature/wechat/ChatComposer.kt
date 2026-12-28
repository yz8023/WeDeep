package com.zeroui.template.feature.wechat

import android.widget.Toast
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.DisposableEffect
import androidx.core.content.ContextCompat
import android.Manifest
import android.content.pm.PackageManager
import com.zeroui.template.wechat.ClassicEmoji
import com.zeroui.template.wechat.VoiceRecorder
import androidx.compose.foundation.Image
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zeroui.kit.components.HorizontalDivider
import com.zeroui.kit.components.Icon
import com.zeroui.kit.components.IconButton
import com.zeroui.kit.components.Text
import com.zeroui.kit.components.TextButton
import com.zeroui.kit.components.TextField
import com.zeroui.kit.theme.ZeroTheme

private enum class ComposerPanel { None, Emoji, More, Voice }

/** Icons are SVG path data (24x24 viewport), drawn as strokes. */
private fun svgIcon(name: String, vararg paths: String): ImageVector {
    val builder = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    paths.forEach { d ->
        builder.addPath(
            pathData = addPathNodes(d),
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.6f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }
    return builder.build()
}

private val IconVoice = svgIcon("Voice",
    "M12 2a10 10 0 1 0 0 20a10 10 0 1 0 0-20z", "M7.5 10v4", "M10.5 8v8", "M13.5 8v8", "M16.5 10v4")
private val IconKeyboard = svgIcon("Keyboard",
    "M2.5 6.5h19v11h-19z", "M6 10h.01", "M9 10h.01", "M12 10h.01", "M15 10h.01", "M18 10h.01", "M7 14h10")
private val IconSmile = svgIcon("Smile",
    "M12 2a10 10 0 1 0 0 20a10 10 0 1 0 0-20z", "M8 9v.5", "M16 9v.5", "M8 14c1 2 7 2 8 0")
private val IconPlus = svgIcon("PlusCircle",
    "M12 2a10 10 0 1 0 0 20a10 10 0 1 0 0-20z", "M12 8v8", "M8 12h8")
private val IconAlbum = svgIcon("Album",
    "M3 5h18v14H3z", "M3 16l5-5 4 4 3-3 6 6", "M15 9.5a1.5 1.5 0 1 0 0-.01")
private val IconCamera = svgIcon("Camera",
    "M3 8h4l2-3h6l2 3h4v11H3z", "M12 10a3.5 3.5 0 1 0 0 7a3.5 3.5 0 1 0 0-7z")
private val IconVideo = svgIcon("Video",
    "M3 7h12v10H3z", "M15 11l6-3v8l-6-3")
private val IconLocation = svgIcon("Location",
    "M12 21s-7-6.2-7-11.5a7 7 0 0 1 14 0C19 14.8 12 21 12 21z", "M12 12a2.5 2.5 0 1 0 0-5a2.5 2.5 0 1 0 0 5z")
private val IconPacket = svgIcon("RedPacket",
    "M5 3h14v18H5z", "M5 9h14", "M12 12.5v3", "M10.5 14h3")
private val IconGift = svgIcon("Gift",
    "M4 10h16v10H4z", "M3 7h18v3H3z", "M12 7v13", "M12 7c-2-3.5-5.5-3-5.5-1S12 7 12 7z", "M12 7c2-3.5 5.5-3 5.5-1S12 7 12 7z")
private val IconTransfer = svgIcon("Transfer",
    "M3 8h14l-3-3", "M21 16H7l3 3")
private val IconMic = svgIcon("Mic",
    "M9 3.5a3 3 0 0 1 6 0v7a3 3 0 0 1-6 0z", "M5.5 11a6.5 6.5 0 0 0 13 0", "M12 17.5V21", "M9 21h6")

/** [available] items are wired up; the rest show 规划中 and explain on tap. */
private data class MoreItem(val label: String, val icon: ImageVector, val available: Boolean = false)

private val MoreChoices = listOf(
    MoreItem("相册", IconAlbum, available = true), MoreItem("拍摄", IconCamera, available = true),
    MoreItem("视频", IconVideo, available = true), MoreItem("视频通话", IconVideo),
    MoreItem("位置", IconLocation), MoreItem("红包", IconPacket), MoreItem("礼物", IconGift),
    MoreItem("转账", IconTransfer), MoreItem("语音输入", IconMic),
)

/** Classic WeChat emoticon names; text is inserted as "[名称]" the way WeChat stores it. */
private val EmoticonNames = listOf(
    "微笑" to 0, "撇嘴" to 5, "色" to 1, "发呆" to 3, "得意" to 2, "流泪" to 4, "害羞" to 6, "闭嘴" to 3,
    "睡" to 7, "大哭" to 4, "尴尬" to 6, "发怒" to 8, "调皮" to 9, "呲牙" to 2, "惊讶" to 10, "难过" to 4,
    "酷" to 11, "冷汗" to 6, "抓狂" to 8, "偷笑" to 1, "愉快" to 0, "白眼" to 3, "傲慢" to 11, "饥饿" to 7,
    "困" to 7, "惊恐" to 10, "流汗" to 6, "憨笑" to 0, "悠闲" to 3, "咒骂" to 8, "疑问" to 10, "晕" to 3,
    "衰" to 4, "擦汗" to 6, "坏笑" to 1, "鄙视" to 11, "委屈" to 4, "阴险" to 1, "亲亲" to 0, "吓" to 10,
    "可怜" to 4, "鼓掌" to 2, "哈欠" to 7, "拥抱" to 0, "握手" to 0, "胜利" to 2, "爱心" to 9, "心碎" to 4,
)

@Composable
fun ChatComposer(
    modifier: Modifier = Modifier,
    onSend: (String) -> Unit = {},
    onSendMedia: (android.net.Uri, Boolean) -> Unit = { _, _ -> },
    onSendVoice: (File, Long) -> Unit = { file, _ -> file.delete() },
) {
    val context = LocalContext.current
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) onSendMedia(uri, false) }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) onSendMedia(uri, true) }
    val appContext = LocalContext.current
    var cameraFile by remember { mutableStateOf<File?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val file = cameraFile
        cameraFile = null
        if (saved && file != null && file.length() > 0) onSendMedia(contentUri(appContext, file), false) else file?.delete()
    }
    var panel by remember { mutableStateOf(ComposerPanel.None) }
    var text by remember { mutableStateOf("") }
    fun notReady(feature: String = "该功能") = Toast.makeText(context, "$feature 规划中，暂未接入，目前支持文字消息", Toast.LENGTH_SHORT).show()

    Column(modifier.fillMaxWidth().imePadding()) {
        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().background(ZeroTheme.colors.page).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { panel = if (panel == ComposerPanel.Voice) ComposerPanel.None else ComposerPanel.Voice }) {
                Icon(if (panel == ComposerPanel.Voice) IconKeyboard else IconVoice, contentDescription = "语音", tint = ZeroTheme.colors.content)
            }
            if (panel == ComposerPanel.Voice) {
                HoldToTalk(
                    modifier = Modifier.weight(1f),
                    onRecorded = onSendVoice,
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
            IconButton(onClick = { panel = if (panel == ComposerPanel.Emoji) ComposerPanel.None else ComposerPanel.Emoji }) {
                Icon(if (panel == ComposerPanel.Emoji) IconKeyboard else IconSmile, contentDescription = "表情", tint = ZeroTheme.colors.content)
            }
            if (text.isBlank()) {
                IconButton(onClick = { panel = if (panel == ComposerPanel.More) ComposerPanel.None else ComposerPanel.More }) {
                    Icon(IconPlus, contentDescription = "更多", tint = ZeroTheme.colors.content)
                }
            } else {
                TextButton(text = "发送", onClick = { onSend(text); text = "" })
            }
        }
        when (panel) {
            ComposerPanel.Emoji -> EmojiPanel(
                onPick = { text += "[$it]" },
                onSend = { if (text.isNotBlank()) { onSend(text); text = "" } },
                canSend = text.isNotBlank(),
            )
            ComposerPanel.More -> MorePanel(onPick = { item ->
                when (item.label) {
                    "相册" -> imagePicker.launch(arrayOf("image/*"))
                    "视频" -> videoPicker.launch(arrayOf("video/*"))
                    "拍摄" -> {
                        val file = File(appContext.cacheDir, "share/camera_${System.currentTimeMillis()}.jpg")
                        file.parentFile?.mkdirs()
                        cameraFile = file
                        camera.launch(contentUri(appContext, file))
                    }
                    else -> notReady(item.label)
                }
            })
            else -> Unit
        }
    }
}

/** Emoticon grid in the WeChat style: a paged grid with a send button at the bottom right. */
@Composable
private fun EmojiPanel(onPick: (String) -> Unit, onSend: () -> Unit, canSend: Boolean) {
    Column(Modifier.fillMaxWidth().height(260.dp).background(ZeroTheme.colors.page)) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(8),
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
        ) {
            items(ClassicEmojiNames.size) { i ->
                val name = ClassicEmojiNames[i]
                Box(
                    Modifier.padding(4.dp).size(36.dp).clip(RoundedCornerShape(8.dp)).clickable { onPick(name) },
                    contentAlignment = Alignment.Center,
                ) {
                    EmojiFace(i, name)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(text = "发送", enabled = canSend, onClick = onSend)
        }
    }
}

/** Hand-drawn stand-in for an emoticon: a yellow face whose eyes and mouth follow [kind]. */
@Composable
private fun Emoticon(kind: Int) {
    val skin = Color(0xFFFFCC4D)
    val ink = Color(0xFF5C3B12)
    Canvas(Modifier.size(28.dp)) {
        val r = size.minDimension / 2f
        val c = Offset(size.width / 2f, size.height / 2f)
        drawCircle(skin, radius = r, center = c)
        val eyeY = c.y - r * 0.2f
        val ex = r * 0.38f
        val stroke = Stroke(width = r * 0.12f, cap = StrokeCap.Round)
        val mouthY = c.y + r * 0.3f
        when (kind) {
            // Eyes open, closed-eye arcs, tears, angry brows, and mouths for each mood.
            0 -> { // smile
                drawCircle(ink, r * 0.1f, Offset(c.x - ex, eyeY)); drawCircle(ink, r * 0.1f, Offset(c.x + ex, eyeY))
                drawArc(ink, 20f, 140f, false, Offset(c.x - r * 0.45f, mouthY - r * 0.2f), Size(r * 0.9f, r * 0.5f), style = stroke)
            }
            1 -> { // smirk / laugh
                drawArc(ink, 200f, 140f, false, Offset(c.x - ex - r * 0.1f, eyeY - r * 0.1f), Size(r * 0.2f, r * 0.2f), style = stroke)
                drawArc(ink, 200f, 140f, false, Offset(c.x + ex - r * 0.1f, eyeY - r * 0.1f), Size(r * 0.2f, r * 0.2f), style = stroke)
                drawArc(ink, 0f, 180f, false, Offset(c.x - r * 0.4f, mouthY - r * 0.2f), Size(r * 0.8f, r * 0.5f), style = stroke)
            }
            2 -> { // grin with teeth
                drawCircle(ink, r * 0.1f, Offset(c.x - ex, eyeY)); drawCircle(ink, r * 0.1f, Offset(c.x + ex, eyeY))
                drawArc(ink, 0f, 180f, true, Offset(c.x - r * 0.45f, mouthY - r * 0.25f), Size(r * 0.9f, r * 0.6f))
            }
            3 -> { // blank / dull
                drawLine(ink, Offset(c.x - ex - r * 0.1f, eyeY), Offset(c.x - ex + r * 0.1f, eyeY), r * 0.12f, StrokeCap.Round)
                drawLine(ink, Offset(c.x + ex - r * 0.1f, eyeY), Offset(c.x + ex + r * 0.1f, eyeY), r * 0.12f, StrokeCap.Round)
                drawLine(ink, Offset(c.x - r * 0.3f, mouthY), Offset(c.x + r * 0.3f, mouthY), r * 0.12f, StrokeCap.Round)
            }
            4 -> { // crying
                drawCircle(ink, r * 0.1f, Offset(c.x - ex, eyeY)); drawCircle(ink, r * 0.1f, Offset(c.x + ex, eyeY))
                drawArc(ink, 200f, 140f, false, Offset(c.x - r * 0.45f, mouthY), Size(r * 0.9f, r * 0.5f), style = stroke)
                drawCircle(Color(0xFF6CC3FF), r * 0.08f, Offset(c.x - ex, eyeY + r * 0.25f))
            }
            5 -> { // pout
                drawCircle(ink, r * 0.1f, Offset(c.x - ex, eyeY)); drawCircle(ink, r * 0.1f, Offset(c.x + ex, eyeY))
                drawCircle(ink, r * 0.12f, Offset(c.x, mouthY), style = Stroke(r * 0.1f))
            }
            6 -> { // shy / embarrassed
                drawLine(ink, Offset(c.x - ex - r * 0.1f, eyeY), Offset(c.x - ex + r * 0.1f, eyeY), r * 0.12f, StrokeCap.Round)
                drawLine(ink, Offset(c.x + ex - r * 0.1f, eyeY), Offset(c.x + ex + r * 0.1f, eyeY), r * 0.12f, StrokeCap.Round)
                drawArc(ink, 20f, 140f, false, Offset(c.x - r * 0.25f, mouthY), Size(r * 0.5f, r * 0.3f), style = stroke)
            }
            7 -> { // sleep
                drawArc(ink, 200f, 140f, false, Offset(c.x - ex - r * 0.1f, eyeY - r * 0.1f), Size(r * 0.2f, r * 0.2f), style = stroke)
                drawArc(ink, 200f, 140f, false, Offset(c.x + ex - r * 0.1f, eyeY - r * 0.1f), Size(r * 0.2f, r * 0.2f), style = stroke)
                drawCircle(ink, r * 0.1f, Offset(c.x, mouthY))
            }
            8 -> { // angry
                drawLine(ink, Offset(c.x - ex - r * 0.2f, eyeY - r * 0.3f), Offset(c.x - ex + r * 0.15f, eyeY - r * 0.15f), r * 0.1f, StrokeCap.Round)
                drawLine(ink, Offset(c.x + ex + r * 0.2f, eyeY - r * 0.3f), Offset(c.x + ex - r * 0.15f, eyeY - r * 0.15f), r * 0.1f, StrokeCap.Round)
                drawCircle(ink, r * 0.1f, Offset(c.x - ex, eyeY)); drawCircle(ink, r * 0.1f, Offset(c.x + ex, eyeY))
                drawArc(ink, 200f, 140f, false, Offset(c.x - r * 0.4f, mouthY), Size(r * 0.8f, r * 0.5f), style = stroke)
            }
            9 -> { // playful wink
                drawCircle(ink, r * 0.1f, Offset(c.x - ex, eyeY))
                drawArc(ink, 200f, 140f, false, Offset(c.x + ex - r * 0.1f, eyeY - r * 0.1f), Size(r * 0.2f, r * 0.2f), style = stroke)
                drawArc(ink, 20f, 140f, false, Offset(c.x - r * 0.45f, mouthY - r * 0.2f), Size(r * 0.9f, r * 0.5f), style = stroke)
            }
            10 -> { // surprised
                drawCircle(ink, r * 0.1f, Offset(c.x - ex, eyeY)); drawCircle(ink, r * 0.1f, Offset(c.x + ex, eyeY))
                drawCircle(ink, r * 0.15f, Offset(c.x, mouthY), style = Stroke(r * 0.1f))
            }
            else -> { // cool: sunglasses
                drawRoundRectGlasses(ink, c, r, eyeY)
                drawArc(ink, 20f, 140f, false, Offset(c.x - r * 0.4f, mouthY - r * 0.2f), Size(r * 0.8f, r * 0.45f), style = stroke)
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRoundRectGlasses(ink: Color, c: Offset, r: Float, eyeY: Float) {
    drawRect(ink, Offset(c.x - r * 0.65f, eyeY - r * 0.1f), Size(r * 0.55f, r * 0.25f))
    drawRect(ink, Offset(c.x + r * 0.1f, eyeY - r * 0.1f), Size(r * 0.55f, r * 0.25f))
}

/** Press and hold to record; release to send. Recordings under one second are dropped. */
@Composable
private fun HoldToTalk(modifier: Modifier, onRecorded: (File, Long) -> Unit) {
    val context = LocalContext.current
    val recorder = remember { VoiceRecorder() }
    var recording by remember { mutableStateOf(false) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(context, "需要录音权限才能发送语音", Toast.LENGTH_SHORT).show()
    }
    DisposableEffect(recorder) { onDispose { if (recording) recorder.stop() } }
    Box(
        modifier
            .height(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(ZeroTheme.colors.card)
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        micPermission.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        val file = File(context.cacheDir, "voice-${UUID.randomUUID()}.pcm")
                        if (recorder.start(file)) {
                            recording = true
                            tryAwaitRelease()
                            val ms = recorder.stop()
                            recording = false
                            if (ms < 1000) {
                                file.delete()
                                Toast.makeText(context, "说话时间太短", Toast.LENGTH_SHORT).show()
                            } else {
                                onRecorded(file, ms)
                            }
                        } else {
                            Toast.makeText(context, "无法打开麦克风", Toast.LENGTH_SHORT).show()
                        }
                    }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(if (recording) "松开 发送" else "按住 说话", fontSize = 15.sp, color = ZeroTheme.colors.content)
    }
}

@Composable
private fun MorePanel(onPick: (MoreItem) -> Unit) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        modifier = Modifier.fillMaxWidth().height(230.dp).background(ZeroTheme.colors.page).padding(vertical = 16.dp),
    ) {
        items(MoreChoices) { item ->
            Column(
                Modifier.fillMaxWidth().clickable { onPick(item) }.padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)).background(ZeroTheme.colors.card),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(item.icon, contentDescription = item.label, tint = ZeroTheme.colors.content, modifier = Modifier.size(28.dp))
                }
                Spacer(Modifier.height(6.dp))
                Text(item.label, fontSize = 12.sp, color = ZeroTheme.colors.contentMuted)
                if (!item.available) Text("规划中", fontSize = 10.sp, color = ZeroTheme.colors.contentMuted)
            }
        }
    }
}

/**
 * Names of the classic WeChat emoticons, in WeChat's index order (qqemoji/N.wxam).
 * Only 0–87 are listed: the names for 88 onward were checked against the artwork and did not match.
 */
private val ClassicEmojiNames = listOf(
    "微笑",
    "撇嘴",
    "色",
    "发呆",
    "得意",
    "流泪",
    "害羞",
    "闭嘴",
    "睡",
    "大哭",
    "尴尬",
    "发怒",
    "调皮",
    "呲牙",
    "惊讶",
    "难过",
    "酷",
    "冷汗",
    "抓狂",
    "吐",
    "偷笑",
    "愉快",
    "白眼",
    "傲慢",
    "饥饿",
    "困",
    "惊恐",
    "流汗",
    "憨笑",
    "悠闲",
    "大兵",
    "奋斗",
    "咒骂",
    "疑问",
    "嘘",
    "晕",
    "折磨",
    "衰",
    "骷髅",
    "敲打",
    "再见",
    "擦汗",
    "抠鼻",
    "鼓掌",
    "糗大了",
    "坏笑",
    "左哼哼",
    "右哼哼",
    "哈欠",
    "鄙视",
    "委屈",
    "快哭了",
    "阴险",
    "亲亲",
    "吓",
    "可怜",
    "菜刀",
    "西瓜",
    "啤酒",
    "篮球",
    "乒乓",
    "咖啡",
    "饭",
    "猪头",
    "玫瑰",
    "凋谢",
    "嘴唇",
    "爱心",
    "心碎",
    "蛋糕",
    "闪电",
    "炸弹",
    "刀",
    "足球",
    "瓢虫",
    "便便",
    "月亮",
    "太阳",
    "礼物",
    "拥抱",
    "强",
    "弱",
    "握手",
    "胜利",
    "抱拳",
    "勾引",
    "拳头",
    "差劲"
)

/** The decoded WeChat artwork when this device has WeChat installed; the hand-drawn face otherwise. */
@Composable
private fun EmojiFace(index: Int, name: String) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, index) {
        value = withContext(Dispatchers.IO) { ClassicEmoji.load(context, index)?.asImageBitmap() }
    }
    val loaded = bitmap
    if (loaded != null) {
        Image(bitmap = loaded, contentDescription = name, modifier = Modifier.size(30.dp))
    } else {
        Emoticon(EmoticonNames.firstOrNull { it.first == name }?.second ?: 0)
    }
}
