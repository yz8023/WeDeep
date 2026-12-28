package com.zeroui.template.wechat

import java.io.File
import java.util.UUID

/** 24 kHz mono 16-bit PCM -> SILK v3, the layout WeChat voice files use. */
object SilkEncoder {
    private val loaded by lazy { runCatching { System.loadLibrary("wedeep_silk") }.isSuccess }
    private external fun encodeNative(source: String, destination: String): Int

    /** Encodes [pcm] into [output] through a pending file, so a failed run never leaves a partial output. */
    @Synchronized fun encode(pcm: File, output: File): File {
        check(loaded) { "SILK encoder unavailable for this ABI" }
        check(pcm.length() in 2..(64L * 1024 * 1024)) { "录音长度不在范围内" }
        output.parentFile?.mkdirs()
        val pending = File(output.parentFile, "${output.name}-${UUID.randomUUID()}.pending")
        try {
            val code = encodeNative(pcm.path, pending.path)
            check(code == 0 && pending.length() > 10) { "SILK encode failed: $code" }
            val head = pending.inputStream().use { input -> ByteArray(10).also { input.read(it) } }
            check(head.size == 10 && head[0] == 2.toByte() && String(head, 1, 9, Charsets.US_ASCII) == "#!SILK_V3") { "SILK header missing" }
            check(pending.renameTo(output)) { "SILK output promotion failed" }
            return output
        } finally {
            pending.delete()
        }
    }
}
