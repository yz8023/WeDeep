package com.zeroui.template.diagnostics
import android.app.Activity
import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.os.Bundle
import app.wedeep.core.crypto.*
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
class AccountMediaRegressionInstrumentation:Instrumentation() {
 override fun onCreate(arguments:Bundle?){start()}
 override fun onStart(){
  val hub=(targetContext.applicationContext as ZeroApp).container.wechat
  val base=File(hub.workspace.base,"account-media-regression/${java.util.UUID.randomUUID()}")
  val ws=Workspace(targetContext,base);val checks=mutableListOf<String>();var failed:Exception?=null
  val result=Bundle()
  try {
   val real="u0_com.tencent.mm_"+"a".repeat(32)
   val names=listOf(real,"edit_fixture_abc","artifact_fixture_abc","saf_ui_fixture_abc","voice_fixture_abc","import_image_fixture")
   for(id in names){ws.dir(id).mkdirs();ws.plain(id).writeText("fixture");ws.writeMeta(AccountMeta(id,source=if(id==real) Source.Root.name else Source.Import.name))}
   check(ws.visibleAccounts()==listOf(real));checks+="diagnostic_namespaces_hidden"
   val imported="import_real_snapshot";ws.dir(imported).mkdirs();ws.plain(imported).writeText("fixture");ws.writeMeta(AccountMeta(imported))
   check(ws.visibleAccounts().toSet()==setOf(real,imported));checks+="real_import_preserved"
   val id="credential_regression";ws.dir(id).mkdirs()
   val fixture=File(hub.workspace.base.parentFile!!.parentFile!!,"work/artifact-fixtures/compat1_1024")
   File(fixture,"plain.db").copyTo(ws.plain(id))
   SQLiteDatabase.openDatabase(ws.plain(id).path,null,SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use {d->
    d.execSQL("CREATE TABLE rcontact(username TEXT PRIMARY KEY,nickname TEXT)")
    d.execSQL("CREATE TABLE userinfo(id INTEGER PRIMARY KEY,value TEXT)")
    d.execSQL("INSERT INTO userinfo VALUES(2,'fixture-self')")
    d.execSQL("INSERT INTO userinfo VALUES(4,'Fixture User')")
   }
   val p=Json.parseToJsonElement(File(fixture,"params.json").readText()).jsonObject
   val uin=p.getValue("uin").jsonPrimitive.content;val device=p.getValue("device").jsonPrimitive.content
   val salt=p.getValue("salt").jsonPrimitive.content
   File(fixture,"raw/EnMicroMsg.db").copyTo(ws.rawDb(id))
   val c=CredentialDiscovery.discover(ws.prefsDir(id),ws.keyInfo(id),id,uin,device)
   val key=DatabaseCipher.probe(ws.rawDb(id),c,id)
   check(ws.rawDb(id).delete());DatabaseCipher.encrypt(ws.plain(id),ws.rawDb(id),key,ByteArray(16) {i->salt.substring(i*2,i*2+2).toInt(16).toByte()})
   ws.writeMeta(AccountMeta(id,uin=uin,imei=device,decryptedAt=1,profile="compat1",pageSize=1024,salt=salt))
   val prepared=runBlocking {AccountService(ws).prepare(id,force=true)}
   check(prepared is PrepareResult.Ready) {"Verified credential reuse failed: $prepared"};checks+="verified_uin_device_reused"
   check(ws.readMeta(id)?.selfUser=="fixture-self");checks+="self_identity_from_userinfo"
   val media=MediaResolver(ws,object:RootChannel(){override fun exec(script:String):Pair<Int,String> = error("Unexpected Root")})
   val image=File(ws.media(id),"image2/ab/cd/th_abcdef01").apply {parentFile!!.mkdirs()}
   Bitmap.createBitmap(12,12,Bitmap.Config.ARGB_8888).let {b->try {image.outputStream().use {b.compress(Bitmap.CompressFormat.PNG,100,it)}} finally {b.recycle()}}
   check(hub.images.load(media.image(id,"THUMBNAIL_DIRPATH://th_abcdef01")!!,50)!=null);checks+="import_image_decodes"
   val avatar=File(ws.media(id),app.wedeep.core.media.MediaPaths.avatarDir("fixture-self")+"/hd_avatar").apply {parentFile!!.mkdirs()};image.copyTo(avatar)
   check(media.avatar(id,"fixture-self")==avatar);checks+="hd_avatar_found"
   val v=File(ws.media(id),"video/clip.mp4").apply {parentFile!!.mkdirs();writeText("synthetic-video-path")}
   check(media.video(id,"clip.mp4")==v);checks+="video_extension_resolves"
   check(hub.liveWriter.enabled)
  } catch(e:Exception){failed=e}
  if(failed==null) base.deleteRecursively()
  File(hub.workspace.base,"account-media-regression.json").writeText(buildJsonObject{put("status",if(failed==null) "PASS" else "FAIL");put("checks",JsonArray(checks.map(::JsonPrimitive)));put("synthetic_only",true);put("live_writeback",false);failed?.let {put("error",it.toString());put("trace",it.stackTraceToString().take(3000))}}.toString())
  result.putString(if(failed==null) "result" else "error",if(failed==null) "ACCOUNT_MEDIA_REGRESSION_PASSED" else failed.toString());finish(if(failed==null) Activity.RESULT_OK else Activity.RESULT_CANCELED,result)
 }
}
