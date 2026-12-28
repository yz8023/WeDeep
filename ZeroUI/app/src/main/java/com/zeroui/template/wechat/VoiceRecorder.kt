package com.zeroui.template.wechat

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import java.io.FileOutputStream

/**
 * Records the microphone as raw 24 kHz mono 16-bit PCM, the input [SilkEncoder] expects.
 * Recording stops at [MaxSeconds] on its own. Call [start] and [stop] from the UI thread.
 */
class VoiceRecorder {
    @Volatile private var running = false
    private var worker: Thread? = null
    private var samples = 0L

    /** Starts recording into [target]. Returns false when the microphone cannot be opened. */
    @SuppressLint("MissingPermission")
    fun start(target: File): Boolean {
        if (running) return false
        val minBuffer = AudioRecord.getMinBufferSize(Rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) return false
        val record = AudioRecord(MediaRecorder.AudioSource.MIC, Rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, Rate / 5 * 2))
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        target.parentFile?.mkdirs()
        val output = FileOutputStream(target)
        samples = 0
        running = true
        record.startRecording()
        worker = Thread {
            val buffer = ShortArray(Rate / 50)
            try {
                while (running && samples < MaxSeconds.toLong() * Rate) {
                    val n = record.read(buffer, 0, buffer.size)
                    if (n <= 0) break
                    val bytes = ByteArray(n * 2)
                    for (i in 0 until n) {
                        bytes[2 * i] = (buffer[i].toInt() and 0xFF).toByte()
                        bytes[2 * i + 1] = (buffer[i].toInt() shr 8).toByte()
                    }
                    output.write(bytes)
                    samples += n
                }
            } finally {
                running = false
                record.stop()
                record.release()
                output.close()
            }
        }.apply { isDaemon = true; start() }
        return true
    }

    /** Stops recording and returns the recorded duration in milliseconds. */
    fun stop(): Long {
        running = false
        worker?.join(2000)
        worker = null
        return samples * 1000 / Rate
    }

    companion object {
        const val Rate = 24000
        const val MaxSeconds = 60
    }
}
