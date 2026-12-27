package com.zeroui.template.wechat

import app.wedeep.core.media.MediaPaths
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Offline SILK -> 24 kHz mono PCM/WAV; cache path is provided by the selected account. */
object SilkDecoder {
    private val loaded by lazy { runCatching { System.loadLibrary("wedeep_silk") }.isSuccess }
    private external fun decodeNative(source: String,destination: String): Int
    @Synchronized fun playable(source: File,cache: File): File {
        val header = source.inputStream().use { input -> ByteArray(16).also { input.read(it) } }
        if(!MediaPaths.isSilk(header)) return source
        check(loaded) { "SILK decoder unavailable for this ABI" }
        check(source.length() in 10..(16L*1024*1024)) { "SILK input size out of range" }
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while(true) { val n=input.read(buffer); if(n<0) break; digest.update(buffer,0,n) }
        }
        val key = digest.digest().joinToString("") { "%02x".format(it) }
        val directory = File(cache,"voice-decoded").apply { mkdirs() }
        val result = File(directory,"$key.wav")
        if(validWave(result)) return result
        val pending = File(directory,"$key-${UUID.randomUUID()}.pending")
        try {
            val code = decodeNative(source.path,pending.path)
            check(code == 0 && validWave(pending)) { "SILK decode failed: $code" }
            check(pending.renameTo(result)) { "SILK cache promotion failed" }
            return result
        } finally { pending.delete() }
    }
    private fun validWave(file: File): Boolean {
        if(!file.isFile || file.length() <= 44) return false
        val header = file.inputStream().use { input -> ByteArray(44).also { check(input.read(it) == 44) } }
        fun u32(at: Int) = (0..3).fold(0L) { v,i -> v or ((header[at+i].toLong() and 255) shl (8*i)) }
        return String(header,0,4,Charsets.US_ASCII) == "RIFF" && String(header,8,4,Charsets.US_ASCII) == "WAVE" &&
            u32(24) == 24000L && u32(40) == file.length()-44
    }
}
