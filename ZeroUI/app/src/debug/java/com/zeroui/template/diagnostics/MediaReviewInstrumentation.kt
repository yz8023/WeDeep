package com.zeroui.template.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Bundle
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import java.io.File
import java.util.UUID

/** Synthetic SILK/quality samples only; source voice recordings are not enumerated. */
class MediaReviewInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { start() }
    override fun onStart() {
        val result = Bundle()
        val hub = (targetContext.applicationContext as ZeroApp).container.wechat
        val report = File(hub.workspace.base,"media-review-result.json")
        try {
            val base = File(hub.workspace.base,"media-review/${UUID.randomUUID()}").apply { mkdirs() }
            val rates = mutableListOf<Long>()
            for(name in listOf("tone.silk","tone-wechat.silk")) {
                val input = File(base,name)
                targetContext.assets.open(name).use { from -> input.outputStream().use { from.copyTo(it) } }
                val playable = SilkDecoder.playable(input,File(base,name+"-cache"))
                check(playable.length() > 44)
                check(SilkDecoder.playable(input,File(base,name+"-cache")) == playable)
                val metadata = MediaMetadataRetriever()
                try {
                    metadata.setDataSource(playable.path)
                    val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                    check(duration in 900..1100)
                    rates += duration
                } finally { metadata.release() }
            }
            val malformed = File(base,"invalid.silk").apply { writeBytes("#!SILK_V3".toByteArray()+byteArrayOf(0x7f,0x7f)) }
            check(runCatching { SilkDecoder.playable(malformed,File(base,"bad-cache")) }.isFailure)
            check(File(base,"bad-cache").walkTopDown().none { it.name.endsWith(".pending") })
            val ws = Workspace(targetContext,File(base,"images"))
            val id = "import_image_fixture"
            val dbFile = ws.plain(id).apply { parentFile!!.mkdirs() }
            SQLiteDatabase.openOrCreateDatabase(dbFile,null).use { db ->
                db.execSQL("CREATE TABLE message(msgId INTEGER PRIMARY KEY,msgSvrId INTEGER,type INTEGER,isSend INTEGER,createTime INTEGER,talker TEXT,content TEXT,imgPath TEXT)")
                db.execSQL("INSERT INTO message VALUES(1,123,3,0,1000,'fixture','', 'THUMBNAIL_DIRPATH://th_abcdef01')")
                db.execSQL("CREATE TABLE ImgInfo2(id INTEGER PRIMARY KEY,msgSvrId INTEGER,msglocalid INTEGER,msgTalker TEXT,bigImgPath TEXT,midImgPath TEXT,hevcPath TEXT,thumbImgPath TEXT)")
                db.execSQL("INSERT INTO ImgInfo2 VALUES(1,123,999,'fixture','actual-original.jpg','','','THUMBNAIL_DIRPATH://th_abcdef01')")
            }
            ws.writeMeta(AccountMeta(id))
            val dir = File(ws.media(id),"image2/ab/cd").apply { mkdirs() }
            val thumbnail = File(dir,"th_abcdef01")
            val original = File(dir,"actual-original.jpg")
            fun image(file: File,size: Int) {
                val bitmap = Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
                try { file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG,90,it) } } finally { bitmap.recycle() }
            }
            image(thumbnail,16); image(original,64)
            val resolver = MediaResolver(ws,object : RootChannel() { override fun exec(script: String): Pair<Int,String> = error("Unexpected shell") })
            val full = resolver.imageAsset(id,"THUMBNAIL_DIRPATH://th_abcdef01",false,1)!!
            check(full.file == original && !full.isThumbnail)
            check(resolver.imageAsset(id,"THUMBNAIL_DIRPATH://th_abcdef01",true,1)!!.isThumbnail)
            original.delete()
            val fallback = resolver.imageAsset(id,"THUMBNAIL_DIRPATH://th_abcdef01",false,1)!!
            check(fallback.file == thumbnail && fallback.isThumbnail)
            result.putString("result","MEDIA_REVIEW_PASSED")
            report.writeText("{\"status\":\"PASS\",\"silk_standard_and_wechat_header\":true,\"wav_duration_ms\":[${rates.joinToString()}],\"decoder_cache_reused\":true,\"malformed_rejected_pending_cleaned\":true,\"imginfo_srvid_preferred\":true,\"indexed_original_selected\":true,\"thumbnail_fallback_labelled\":true,\"synthetic_samples_only\":true}\n")
            finish(Activity.RESULT_OK,result)
        } catch(e: Exception) {
            val error = "${e.javaClass.simpleName}:${e.message}".replace('"','\'')
            report.writeText("{\"status\":\"FAIL\",\"error\":\"$error\"}\n")
            result.putString("error",error)
            finish(Activity.RESULT_CANCELED,result)
        }
    }
}
