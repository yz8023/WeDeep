package com.zeroui.template.diagnostics
import android.app.Activity
import android.app.ActivityOptions
import android.app.Instrumentation
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Rect
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import java.io.File
import kotlinx.serialization.json.*
class MediaJumpReviewInstrumentation:Instrumentation() {
 private var display=0
 override fun onCreate(arguments:Bundle?){display=arguments?.getString("display")?.toIntOrNull() ?: 0;start()}
 private fun descendants(n:AccessibilityNodeInfo):List<AccessibilityNodeInfo> = buildList {add(n);for(i in 0 until n.childCount)n.getChild(i)?.let{addAll(descendants(it))}}
 private fun nodes()=(if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.R) uiAutomation.windowsOnAllDisplays else android.util.SparseArray<List<android.view.accessibility.AccessibilityWindowInfo>>().apply{put(display,uiAutomation.windows)}).get(display).orEmpty().flatMap {it.root?.takeIf {r->r.packageName?.toString()=="app.wedeep.test"}?.let(::descendants).orEmpty()}
 private fun waitUntil(check:()->Boolean){val end=SystemClock.elapsedRealtime()+20000;while(SystemClock.elapsedRealtime()<end){if(check())return;Thread.sleep(200)};error("UI wait timeout")}
 override fun onStart(){
  val hub=(targetContext.applicationContext as ZeroApp).container.wechat;val ws=hub.workspace;val old=hub.current.value
  val id="edit_ui_fixture_mediajump_${java.util.UUID.randomUUID().toString().replace("-","")}"
  val checks=mutableListOf<String>();var failure:Exception?=null;val result=Bundle();val jump=File(ws.base,"media-jump-review.json")
  try {
   require(display>0);val info=uiAutomation.serviceInfo;info.flags=info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;uiAutomation.serviceInfo=info
   ws.dir(id).mkdirs();SQLiteDatabase.openOrCreateDatabase(ws.plain(id),null).use {d->
    d.execSQL("CREATE TABLE message(msgId INTEGER PRIMARY KEY,msgSvrId INTEGER,type INTEGER,isSend INTEGER,createTime INTEGER,talker TEXT,content TEXT,imgPath TEXT)")
    d.execSQL("CREATE TABLE rcontact(username TEXT PRIMARY KEY,nickname TEXT,conRemark TEXT,type INTEGER)")
    d.execSQL("INSERT INTO rcontact VALUES('fixture-media','Fixture Media','',3)")
    d.execSQL("INSERT INTO message VALUES(1,101,1,0,1000,'fixture-media','before-media-context','')")
    d.execSQL("INSERT INTO message VALUES(2,102,3,0,2000,'fixture-media','','THUMBNAIL_DIRPATH://th_abcdef01')")
    d.execSQL("INSERT INTO message VALUES(3,103,43,0,3000,'fixture-media','','clip')")
    d.execSQL("INSERT INTO message VALUES(4,104,1,0,4000,'fixture-media','after-media-context','')")
   }
   ws.writeMeta(AccountMeta(id,decryptedAt=1,messageCount=4));hub.select(id)
   for(expected in listOf(3L,2L)) {
    jump.delete()
    val launchIntent=Intent(targetContext,ReviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("page","media:fixture-media").putExtra("talker","fixture-media").putExtra("account",id)
    if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) targetContext.startActivity(launchIntent,ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) else targetContext.startActivity(launchIntent)
    var tile:AccessibilityNodeInfo?=null
    waitUntil {val candidates=nodes().filter {it.actionList.any {a->a.id==AccessibilityNodeInfo.ACTION_LONG_CLICK && a.label?.toString()=="跳转到聊天中的此消息"}};tile=candidates.getOrNull(if(expected==3L)0 else 1);tile!=null}
    val bounds=Rect();tile!!.getBoundsInScreen(bounds);check(!bounds.isEmpty)
    // Semantic long-click exercises the actual production combinedClickable callback.
    check(tile!!.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
    waitUntil {jump.isFile}
    val route=Json.parseToJsonElement(jump.readText()).jsonObject
    check(route.getValue("msgId").jsonPrimitive.long==expected && route.getValue("talker_matches").jsonPrimitive.boolean)
    waitUntil {nodes().any {it.text?.toString()?.contains("after-media-context")==true}}
    checks+="${if(expected==3L) "video" else "image"}_longpress_exact_message_and_context"
   }
   check(hub.liveWriter.enabled)
  }catch(e:Exception){failure=e}
  hub.select(old);ws.deleteAccount(id)
  File(ws.base,"media-jump-review-result.json").writeText(buildJsonObject{put("status",if(failure==null) "PASS" else "FAIL");put("checks",JsonArray(checks.map(::JsonPrimitive)));put("synthetic_only",true);put("display",display);put("live_writeback",false);failure?.let{put("error",it.toString());put("trace",it.stackTraceToString().take(2000))}}.toString())
  result.putString(if(failure==null) "result" else "error",if(failure==null) "MEDIA_JUMP_REVIEW_PASSED" else failure.toString());finish(if(failure==null) Activity.RESULT_OK else Activity.RESULT_CANCELED,result)
 }
}
