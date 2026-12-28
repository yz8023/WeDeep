package com.zeroui.template.wechat

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Classic WeChat emoticons, read at run time from the WeChat app installed on this device
 * (assets/emoji/qqemoji/N.wxam, WXGF containers). No WeChat artwork is bundled in this app.
 */
object ClassicEmoji {
    private const val WECHAT_PACKAGE = "com.tencent.mm"
    private val cache = ConcurrentHashMap<Int, Bitmap>()

    @Volatile private var apk: ZipFile? = null

    /** Decoded emoticon [index], or null when WeChat is not installed or the file cannot be decoded. */
    fun load(context: Context, index: Int): Bitmap? {
        cache[index]?.let { return it }
        val zip = openApk(context) ?: return null
        val entry = zip.getEntry("assets/emoji/qqemoji/$index.wxam") ?: return null
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        val bitmap = WxgfStill.decode(bytes) ?: return null
        cache[index] = bitmap
        return bitmap
    }

    @Synchronized
    private fun openApk(context: Context): ZipFile? {
        apk?.let { return it }
        val path = try {
            context.packageManager.getApplicationInfo(WECHAT_PACKAGE, 0).sourceDir
        } catch (_: Exception) {
            return null
        }
        return try { ZipFile(path).also { apk = it } } catch (_: Exception) { null }
    }
}

/**
 * Still-image reader for WXGF (WeChat HEVC container). Two HEVC pictures mean a transparency mask
 * (first) plus the colour picture (last); a single picture is opaque.
 */
internal object WxgfStill {
    private val VPS_START = byteArrayOf(0, 0, 0, 1, 0x40, 0x01)

    fun decode(bytes: ByteArray): Bitmap? = runCatching {
        val starts = indicesOf(bytes, VPS_START)
        if (starts.isEmpty()) return@runCatching null
        val colour = decodePicture(bytes.copyOfRange(starts.last(), bytes.size)) ?: return@runCatching null
        val mask = if (starts.size >= 2) decodePicture(bytes.copyOfRange(starts[0], starts[1])) else null
        compose(colour, mask)
    }.getOrNull()

    private class Picture(val width: Int, val height: Int, val y: IntArray, val u: IntArray?, val v: IntArray?)

    private fun decodePicture(segment: ByteArray): Picture? {
        val (w, h) = parseSpsSize(segment) ?: return null
        val codec = runCatching { MediaCodec.createDecoderByType("video/hevc") }.getOrNull() ?: return null
        try {
            val format = MediaFormat.createVideoFormat("video/hevc", w, h)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var offset = 0
            var inputDone = false
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: return null
                        val n = minOf(buffer.capacity(), segment.size - offset)
                        buffer.clear()
                        buffer.put(segment, offset, n)
                        offset += n
                        inputDone = offset >= segment.size
                        val flags = if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        codec.queueInputBuffer(index, 0, n, 0, flags)
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                if (out >= 0) {
                    val image = codec.getOutputImage(out)
                    val picture = try {
                        image?.let { toPicture(it) }
                    } finally {
                        image?.close()
                    }
                    codec.releaseOutputBuffer(out, false)
                    if (picture != null) return picture
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return null
                }
            }
            return null
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    private fun toPicture(image: Image): Picture {
        val w = image.width
        val h = image.height
        val y = plane(image, 0, w, h)
        if (image.planes.size < 3) return Picture(w, h, y, null, null)
        return Picture(w, h, y, plane(image, 1, w / 2, h / 2), plane(image, 2, w / 2, h / 2))
    }

    private fun plane(image: Image, index: Int, w: Int, h: Int): IntArray {
        val p = image.planes[index]
        val buffer = p.buffer
        val out = IntArray(w * h)
        for (row in 0 until h) {
            for (col in 0 until w) {
                out[row * w + col] = buffer.get(row * p.rowStride + col * p.pixelStride).toInt() and 0xff
            }
        }
        return out
    }

    private fun compose(colour: Picture, mask: Picture?): Bitmap {
        val w = colour.width
        val h = colour.height
        val alphaSource = if (mask != null && mask.width == w && mask.height == h) mask else null
        val chromaWidth = w / 2
        val pixels = IntArray(w * h)
        for (i in pixels.indices) {
            val x = i % w
            val row = i / w
            val c = colour.y[i] - 16
            val ci = (row / 2) * chromaWidth + x / 2
            val d = (colour.u?.get(ci) ?: 128) - 128
            val e = (colour.v?.get(ci) ?: 128) - 128
            val r = clamp((298 * c + 409 * e + 128) shr 8)
            val g = clamp((298 * c - 100 * d - 208 * e + 128) shr 8)
            val b = clamp((298 * c + 516 * d + 128) shr 8)
            val a = if (alphaSource != null) clamp((alphaSource.y[i] - 16) * 255 / 219) else 255
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun clamp(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v

    private fun indicesOf(bytes: ByteArray, pattern: ByteArray): List<Int> {
        val out = ArrayList<Int>()
        var i = 0
        while (i <= bytes.size - pattern.size) {
            var match = true
            for (k in pattern.indices) {
                if (bytes[i + k] != pattern[k]) { match = false; break }
            }
            if (match) { out.add(i); i += pattern.size } else i++
        }
        return out
    }

    /** Frame size from the SPS of the first picture, or null when it cannot be read. */
    private fun parseSpsSize(segment: ByteArray): Pair<Int, Int>? {
        val rbsp = nalPayload(segment, 33) ?: return null
        val r = BitReader(rbsp)
        r.skip(4)
        val maxSubLayers = r.u(3)
        r.skip(1)
        r.skip(88 + 8) // profile_tier_level: general profile (88 bits) and general level (8 bits)
        val profilePresent = BooleanArray(maxSubLayers)
        val levelPresent = BooleanArray(maxSubLayers)
        for (i in 0 until maxSubLayers) {
            profilePresent[i] = r.u(1) == 1
            levelPresent[i] = r.u(1) == 1
        }
        if (maxSubLayers > 0) for (i in maxSubLayers until 8) r.skip(2)
        for (i in 0 until maxSubLayers) {
            if (profilePresent[i]) r.skip(88)
            if (levelPresent[i]) r.skip(8)
        }
        r.ue() // sps_seq_parameter_set_id
        if (r.ue() == 3) r.skip(1) // chroma_format_idc, separate_colour_plane_flag
        val width = r.ue()
        val height = r.ue()
        return if (width in 1..8192 && height in 1..8192) width to height else null
    }

    /** RBSP bytes (emulation prevention removed) of the first NAL unit of [type], after its 2-byte header. */
    private fun nalPayload(segment: ByteArray, type: Int): ByteArray? {
        var i = findStart(segment, 0)
        while (i >= 0) {
            val nal = i + 3
            if (nal < segment.size && ((segment[nal].toInt() shr 1) and 0x3f) == type) {
                val next = findStart(segment, nal + 2)
                val end = if (next < 0) segment.size else next
                val out = java.io.ByteArrayOutputStream()
                var zeros = 0
                for (k in nal + 2 until end) {
                    val b = segment[k].toInt() and 0xff
                    if (zeros >= 2 && b == 3) { zeros = 0; continue }
                    out.write(b)
                    zeros = if (b == 0) zeros + 1 else 0
                }
                return out.toByteArray()
            }
            i = findStart(segment, nal)
        }
        return null
    }

    private fun findStart(bytes: ByteArray, from: Int): Int {
        var i = from
        while (i + 2 < bytes.size) {
            if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 && bytes[i + 2].toInt() == 1) return i
            i++
        }
        return -1
    }

    private class BitReader(private val data: ByteArray) {
        private var pos = 0L

        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = data[(pos ushr 3).toInt()].toInt()
                v = (v shl 1) or ((byte shr (7 - (pos and 7).toInt())) and 1)
                pos++
            }
            return v
        }

        fun skip(n: Int) { pos += n }

        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) {
                zeros++
                if (zeros > 31) throw IllegalStateException("bad exp-golomb")
            }
            return (((1L shl zeros) - 1) + u(zeros).toLong()).toInt()
        }
    }
}
