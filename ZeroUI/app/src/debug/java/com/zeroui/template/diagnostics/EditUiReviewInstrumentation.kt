package com.zeroui.template.diagnostics

import android.app.Activity
import android.app.ActivityOptions
import android.app.Instrumentation
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*

/** Explicit virtual display and synthetic account only. */
class EditUiReviewInstrumentation : Instrumentation() {
    private var display=0
    private val checks=mutableListOf<String>()
    override fun onCreate(arguments: Bundle?) { display=arguments?.getString("display")?.toIntOrNull() ?: 0; start() }
    private fun descendants(n: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = buildList { add(n); for(i in 0 until n.childCount) n.getChild(i)?.let { addAll(descendants(it)) } }
    private fun nodes(): List<AccessibilityNodeInfo> = (if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.R) uiAutomation.windowsOnAllDisplays else android.util.SparseArray<List<android.view.accessibility.AccessibilityWindowInfo>>().apply{put(display,uiAutomation.windows)}).get(display).orEmpty().flatMap { it.root?.takeIf { n -> n.packageName?.toString()=="app.wedeep.test" }?.let(::descendants).orEmpty() }
    private fun label(n: AccessibilityNodeInfo)=n.text?.toString().orEmpty()+n.contentDescription?.toString().orEmpty()
    private fun waitFor(name: String, condition: () -> Boolean) {
        val end=SystemClock.elapsedRealtime()+20000
        while(SystemClock.elapsedRealtime()<end) { if(condition()) { checks+=name; return }; Thread.sleep(200) }
        error("UI_TIMEOUT:$name")
    }
    private fun click(text: String) {
        val node=nodes().firstOrNull { label(it)==text } ?: error("MISSING:$text")
        val rect=android.graphics.Rect(); node.getBoundsInScreen(rect)
        check(!rect.isEmpty) { "EMPTY_BOUNDS:$text" }
        val now=SystemClock.uptimeMillis()
        for(action in listOf(android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP)) {
            val event=android.view.MotionEvent.obtain(now,SystemClock.uptimeMillis(),action,rect.exactCenterX(),rect.exactCenterY(),0)
            event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
            android.view.InputEvent::class.java.getMethod("setDisplayId",Int::class.javaPrimitiveType).invoke(event,display)
            check(uiAutomation.injectInputEvent(event,true)) { "INPUT_FAILED:$text" }
            event.recycle(); if(action==android.view.MotionEvent.ACTION_DOWN) Thread.sleep(70)
        }
    }
    private fun reach(text: String) {
        for(i in 0..16) {
            if(nodes().any { label(it)==text }) return
            nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            Thread.sleep(250)
        }
        error("NOT_REACHED:$text")
    }
    override fun onStart() {
        val hub=(targetContext.applicationContext as ZeroApp).container.wechat
        val old=hub.current.value; val id="edit_ui_fixture_${UUID.randomUUID().toString().replace("-","")}"
        val result=Bundle(); val report=File(hub.workspace.base,"edit-ui-review-result.json")
        try {
            require(display>0)
            val info=uiAutomation.serviceInfo; info.flags=info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS; uiAutomation.serviceInfo=info
            hub.workspace.dir(id).mkdirs()
            SQLiteDatabase.openOrCreateDatabase(hub.workspace.plain(id),null).use { d ->
                d.execSQL("CREATE TABLE message(msgId INTEGER PRIMARY KEY,type INTEGER,createTime INTEGER,talker TEXT,content TEXT)")
                d.execSQL("INSERT INTO message VALUES(1,1,1000,'fixture','synthetic only')")
                d.execSQL("INSERT INTO message VALUES(2,1,2000,'fixture','synthetic only')")
            }
            hub.workspace.writeMeta(AccountMeta(id,decryptedAt=1,messageCount=2))
            val launchIntent=Intent(targetContext,ReviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("page","edit").putExtra("account",id).putExtra("talker","fixture")
            if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) targetContext.startActivity(launchIntent,ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) else targetContext.startActivity(launchIntent)
            waitFor("editor_loaded") { nodes().any { label(it).contains("副本就绪") } }
            // A rendered ready label can precede the final layout/input-ready frame.
            // Retry only this idempotent mode selection, observing the requested state.
            Thread.sleep(700)
            for(attempt in 0 until 3) {
                if(nodes().any { label(it).contains("yyyy-MM-dd HH:mm:ss.SSS") }) break
                click("指定时间")
                val until=SystemClock.elapsedRealtime()+2000
                while(SystemClock.elapsedRealtime()<until && nodes().none { label(it).contains("yyyy-MM-dd HH:mm:ss.SSS") }) Thread.sleep(100)
            }
            waitFor("absolute_input_visible") { nodes().any { label(it).contains("yyyy-MM-dd HH:mm:ss.SSS") } }
            val input=nodes().filter { it.isEditable }.last()
            check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"2026-12-13 12:34:56.000") }))
            reach("生成数量与时间预览"); click("生成数量与时间预览")
            waitFor("preview_generated") { nodes().any { label(it).contains("预览已生成：2 条，变化 2 条") } }
            reach("查看预览并确认"); click("查看预览并确认")
            waitFor("preview_dialog") { nodes().any { label(it).contains("确认时间修改") } && nodes().any { label(it).contains("实际变化 2 条") } }
            click("确认应用 2 条")
            waitFor("applied") { nodes().any { label(it).contains("已应用 2 条至编辑副本") } }
            reach("恢复全部编辑"); click("恢复全部编辑")
            waitFor("restore_dialog") { nodes().any { label(it).contains("确认恢复原值") } }
            click("确认恢复")
            waitFor("restored") { nodes().any { label(it).contains("已恢复 2 条修改") } }
            SQLiteDatabase.openDatabase(hub.editorRepo.draftFile(id).path,null,SQLiteDatabase.OPEN_READONLY).use { d -> d.rawQuery("SELECT createTime FROM message ORDER BY msgId",null).use { c -> check(c.moveToNext() && c.getLong(0)==1000L); check(c.moveToNext() && c.getLong(0)==2000L) } }
            report.writeText(buildJsonObject { put("status","PASS"); put("display",display); put("checks",JsonArray(checks.map(::JsonPrimitive))); put("synthetic_only",true); put("live_writeback",false) }.toString()+"\n")
            result.putString("result","EDIT_UI_REVIEW_PASSED"); hub.select(old); hub.workspace.deleteAccount(id); finish(Activity.RESULT_OK,result)
        } catch(e: Exception) {
            report.writeText(buildJsonObject { put("status","FAIL"); put("checks",JsonArray(checks.map(::JsonPrimitive))); put("error","${e.javaClass.simpleName}:${e.message}"); put("visible_labels",JsonArray(nodes().map { label(it) }.filter { it.isNotBlank() }.take(50).map(::JsonPrimitive))) }.toString()+"\n")
            result.putString("error","${e.javaClass.simpleName}:${e.message}"); hub.select(old); hub.workspace.deleteAccount(id); finish(Activity.RESULT_CANCELED,result)
        } finally { hub.select(old); hub.workspace.deleteAccount(id) }
    }
}
