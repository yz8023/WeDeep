package com.zeroui.template.diagnostics
import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Build
import android.database.sqlite.SQLiteDatabase
import com.zeroui.template.ZeroApp
import java.io.File
import kotlinx.serialization.json.*
class RootMediaDiagnosticInstrumentation:Instrumentation() {
 private var display=0
 override fun onCreate(arguments:Bundle?) {display=arguments?.getString("display")?.toIntOrNull() ?: 0;start()}
 override fun onStart() {
  val hub=(targetContext.applicationContext as ZeroApp).container.wechat;val ws=hub.workspace
  if(display>0) {
   val launchIntent=android.content.Intent(targetContext,ReviewActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("page","verification")
   if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) targetContext.startActivity(launchIntent,android.app.ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) else targetContext.startActivity(launchIntent)
   Thread.sleep(500)
  }
  val checks=mutableListOf<JsonObject>()
  fun step(name:String,action:()->String) {checks+=buildJsonObject {put("step",name);try {put("result",action())} catch(e:Exception) {put("error",e.toString().replace(Regex("[0-9a-f]{32}"),"<hash>"));put("trace",e.stackTraceToString().take(1800).replace(Regex("[0-9a-f]{32}"),"<hash>"))}}}
  step("lock") {java.io.RandomAccessFile(File(ws.base,"data-task.lock"),"rw").use {f->f.channel.tryLock().use {check(it!=null)}};"ok"}
  step("root") {hub.root.isAvailable().toString()}
  step("discover") {hub.root.listAccounts().size.toString()}
  step("identified_root_accounts") {hub.root.listAccountsWithDatabase().size.toString()}
  val id=ws.accounts().firstOrNull {it.startsWith("u0_") && ws.plain(it).isFile}
  step("visible_accounts") {ws.visibleAccounts().size.toString()}
  if(id!=null) {
   step("snapshot_fresh") {hub.service.isFresh(id).toString()}
   step("self_avatar") {val m=ws.readMeta(id)!!;val f=hub.media.avatar(id,m.selfUser);"identity_present=${m.selfUser.isNotBlank()},decoded=${f!=null && hub.images.load(f,160)!=null}"}
   step("snapshot_directory_preflight") {ws.writableDirectory(ws.dir(id));val probe=File(ws.dir(id),"preflight-${java.util.UUID.randomUUID()}");check(probe.mkdir());check(probe.delete());"ok_no_stop_no_capture"}
   step("root_identity") {val m=ws.readMeta(id)!!;val r=hub.root.identity(id);"source=${m.source},hash_match=${r.accountHash==m.accountHash},user_match=${r.androidUserId==m.androidUserId}"}
   SQLiteDatabase.openDatabase(ws.plain(id).path,null,SQLiteDatabase.OPEN_READONLY).use {db->
    for(type in listOf(3,43)) step("media_$type") {
     var found=0;var decoded=0;var n=0
     db.rawQuery("SELECT msgId,imgPath FROM message WHERE type=? AND imgPath<>'' ORDER BY createTime DESC LIMIT 5",arrayOf(type.toString())).use {c->while(c.moveToNext()) {n++;val file=if(type==3) hub.media.image(id,c.getString(1),true,c.getLong(0)) else hub.media.video(id,c.getString(1));if(file!=null){found++;if(type==3 && hub.images.load(file,160)!=null)decoded++}}}
     "sample=$n,found=$found,decoded=$decoded"
    }
    step("video_body_scan") {
     var scanned=0;var found=0;var playable=0
     db.rawQuery("SELECT imgPath FROM message WHERE type=43 AND imgPath<>'' ORDER BY createTime DESC LIMIT 30",null).use {c->while(c.moveToNext()) {scanned++;val f=hub.media.video(id,c.getString(0));if(f!=null){found++;val r=android.media.MediaMetadataRetriever();try {r.setDataSource(f.path);if(r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let {it>0}==true)playable++} finally {r.release()}}}}
     "scanned=$scanned,found=$found,metadata_valid=$playable"
    }
    step("video_covers") {
     var n=0;var decoded=0
     db.rawQuery("SELECT imgPath FROM message WHERE type=43 AND imgPath<>'' ORDER BY createTime DESC LIMIT 5",null).use {c->while(c.moveToNext()){n++;val f=hub.media.videoThumb(id,c.getString(0));if(f!=null && hub.images.load(f,160)!=null)decoded++}}
     "sample=$n,decoded=$decoded"
    }
    step("avatars") {
     var n=0;var found=0;var decoded=0
     db.rawQuery("SELECT username FROM rcontact WHERE username<>'' LIMIT 8",null).use {c->while(c.moveToNext()){n++;val f=hub.media.avatar(id,c.getString(0));if(f!=null){found++;if(hub.images.load(f,160)!=null)decoded++}}}
     "sample=$n,found=$found,decoded=$decoded"
    }
   }
  }
  File(ws.base,"root-media-diagnostic.json").writeText(JsonArray(checks).toString());val b=Bundle();b.putString("result","ROOT_MEDIA_DIAGNOSTIC_COMPLETE");finish(Activity.RESULT_OK,b)
 }
}
