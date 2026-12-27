package com.zeroui.template.wechat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** State of the background prepare job. */
data class PrepareState(
    val hash: String? = null,
    val running: Boolean = false,
    val progress: PrepareProgress? = null,
    val result: PrepareResult? = null,
    /** True after cancel was requested and before the job has stopped. */
    val cancelling: Boolean = false,
)

/** Decodes and caches bitmaps from media files. */
class ImageCache {
    fun clear() { cache.evictAll() }
    private val cache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun load(file: File, maxEdge: Int): ImageBitmap? {
        val key = "${file.path}:$maxEdge:${file.lastModified()}"
        cache.get(key)?.let { return it.asImageBitmap() }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxEdge || bounds.outHeight / (sample * 2) >= maxEdge) sample *= 2
        val bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        cache.put(key, bmp)
        return bmp.asImageBitmap()
    }
}

/** One account-scoped voice session; every prepared player is released on failure. */
data class VoiceProgress(val msgId: Long? = null,val positionMs: Int = 0,val durationMs: Int = 0,val paused: Boolean = false)
class VoicePlayer {
    private var player: MediaPlayer? = null
    private val _playing = MutableStateFlow<Long?>(null)
    val playing: StateFlow<Long?> = _playing.asStateFlow()
    private val progress = MutableStateFlow(VoiceProgress())
    val position = progress.asStateFlow()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val update = object : Runnable {
        override fun run() {
            val p = player ?: return
            runCatching { progress.value = progress.value.copy(positionMs = p.currentPosition,durationMs = p.duration) }
            handler.postDelayed(this,200)
        }
    }
    @Synchronized fun play(msgId: Long,file: File): Boolean {
        stop()
        val p = MediaPlayer()
        return try {
            p.setDataSource(file.path)
            p.setOnCompletionListener { stop() }
            p.setOnErrorListener { _,_,_ -> stop(); true }
            p.prepare(); p.start()
            player = p
            _playing.value = msgId
            progress.value = VoiceProgress(msgId,0,p.duration,false)
            handler.post(update)
            true
        } catch (_: Exception) { runCatching { p.release() }; false }
    }
    @Synchronized fun togglePause() {
        val p = player ?: return
        runCatching {
            if(progress.value.paused) p.start() else p.pause()
            progress.value = progress.value.copy(paused = !progress.value.paused)
        }
    }
    @Synchronized fun seekTo(positionMs: Int) {
        val p = player ?: return
        runCatching { p.seekTo(positionMs.coerceIn(0,p.duration)); progress.value = progress.value.copy(positionMs = positionMs.coerceIn(0,p.duration)) }
    }
    @Synchronized fun stop() {
        handler.removeCallbacks(update)
        player?.let { runCatching { it.stop() }; runCatching { it.release() } }
        player = null
        _playing.value = null
        progress.value = VoiceProgress()
    }
}
