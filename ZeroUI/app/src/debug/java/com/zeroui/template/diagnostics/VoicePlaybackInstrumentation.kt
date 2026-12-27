package com.zeroui.template.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import java.io.File
import kotlinx.serialization.json.*

/** Uses the real JNI decoder + Android MediaPlayer; generated tone only, not a listening verdict. */
class VoicePlaybackInstrumentation : Instrumentation() {
    override fun onCreate(arguments:Bundle?) { start() }
    override fun onStart() {
        val hub=(targetContext.applicationContext as ZeroApp).container.wechat
        val ws=hub.workspace; val old=hub.current.value; val checks=mutableListOf<String>()
        val base=File(ws.base,"voice-playback-${java.util.UUID.randomUUID()}").apply { mkdirs() }
        val id="voice_fixture_${java.util.UUID.randomUUID().toString().replace("-","")}"
        val result=Bundle()
        fun waitFor(name:String,predicate:()->Boolean) { val end=SystemClock.elapsedRealtime()+7000; while(SystemClock.elapsedRealtime()<end) { if(predicate()) { checks+=name; return }; Thread.sleep(50) }; error("TIMEOUT:$name") }
        try {
            ws.dir(id).mkdirs(); ws.writeMeta(AccountMeta(id)); hub.select(id)
            val input=File(base,"tone.silk"); targetContext.assets.open("tone-wechat.silk").use { from -> input.outputStream().use { from.copyTo(it) } }
            val wave=SilkDecoder.playable(input,File(base,"cache")); val bytes=wave.readBytes(); val payload=bytes.copyOfRange(44,bytes.size)
            val header=bytes.copyOfRange(0,44)
            fun put32(at:Int,v:Int) { for(i in 0..3) header[at+i]=(v ushr (i*8)).toByte() }
            put32(4,36+payload.size*6); put32(40,payload.size*6)
            val long=File(base,"tone-6s.wav"); long.outputStream().use { it.write(header); repeat(6) { _ -> it.write(payload) } }
            var ok=false
            runOnMainSync { ok=hub.voice.play(9001,long) }; check(ok)
            waitFor("playback_progress_advances") { hub.voice.position.value.positionMs in 150..1500 }
            check(hub.voice.position.value.durationMs in 5900..6100 && hub.voice.playing.value==9001L)
            runOnMainSync { hub.voice.togglePause() }
            Thread.sleep(300); val paused=hub.voice.position.value.positionMs
            Thread.sleep(450)
            check(hub.voice.position.value.paused && kotlin.math.abs(hub.voice.position.value.positionMs-paused)<100); checks+="pause_holds_position"
            runOnMainSync { hub.voice.seekTo(2500) }
            Thread.sleep(350); check(hub.voice.position.value.paused && hub.voice.position.value.positionMs in 2400..2600); checks+="seek_while_paused"
            runOnMainSync { hub.voice.togglePause() }
            waitFor("resume_from_seek") { !hub.voice.position.value.paused && hub.voice.position.value.positionMs>2700 }
            runOnMainSync { hub.voice.seekTo(5600) }
            waitFor("completion_releases_player") { hub.voice.playing.value==null && hub.voice.position.value.msgId==null }
            runOnMainSync { ok=hub.voice.play(9002,long) }; check(ok)
            runOnMainSync { hub.select(old) }
            check(hub.voice.playing.value==null && hub.voice.position.value==VoiceProgress()); checks+="account_switch_stops_playback"
            val bad=File(base,"invalid.wav").apply { writeText("invalid media") }
            runOnMainSync { ok=hub.voice.play(9003,bad) }
            check(!ok && hub.voice.playing.value==null); checks+="invalid_media_releases_player"
            File(ws.base,"voice-playback-result.json").writeText(buildJsonObject { put("status","PASS"); put("checks",JsonArray(checks.map(::JsonPrimitive))); put("synthetic_tone",true); put("android_media_player",true); put("listening_confirmed",false); put("real_voice_sample",false) }.toString())
            hub.select(old); hub.voice.stop(); ws.deleteAccount(id); base.deleteRecursively()
            result.putString("result","VOICE_PLAYBACK_PASSED"); finish(Activity.RESULT_OK,result)
        } catch(e:Exception) {
            File(ws.base,"voice-playback-result.json").writeText(buildJsonObject { put("status","FAIL"); put("checks",JsonArray(checks.map(::JsonPrimitive))); put("error",e.toString()) }.toString())
            hub.voice.stop(); hub.select(old); ws.deleteAccount(id)
            result.putString("error",e.toString()); finish(Activity.RESULT_CANCELED,result)
        }
    }
}
