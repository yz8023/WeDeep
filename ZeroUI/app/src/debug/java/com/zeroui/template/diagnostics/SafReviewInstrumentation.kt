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
import app.wedeep.core.contacts.*
import java.io.File
import kotlinx.serialization.json.*

/** Synthetic accounts + explicit virtual display, including the actual system document picker. */
class SafReviewInstrumentation : Instrumentation() {
    private var display=0; private var mode="probe"; private var format=ContactFormat.TXT; private var groups=false
    private val checks=mutableListOf<String>()
    private var picker=""
    override fun onCreate(arguments:Bundle?) {
        display=arguments?.getString("display")?.toIntOrNull() ?: 0
        mode=arguments?.getString("mode") ?: "probe"
        format=ContactFormat.valueOf(arguments?.getString("format") ?: "TXT")
        groups=arguments?.getString("groups")=="true"; start()
    }
    private fun descendants(n:AccessibilityNodeInfo):List<AccessibilityNodeInfo> = buildList { add(n); for(i in 0 until n.childCount) n.getChild(i)?.let { addAll(descendants(it)) } }
    private fun nodes():List<AccessibilityNodeInfo> = (if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.R) uiAutomation.windowsOnAllDisplays else android.util.SparseArray<List<android.view.accessibility.AccessibilityWindowInfo>>().apply{put(display,uiAutomation.windows)}).get(display).orEmpty().flatMap { it.root?.takeIf { n -> n.packageName?.toString() in setOf("app.wedeep.test",picker,"com.android.documentsui","com.coloros.filemanager") }?.let(::descendants).orEmpty() }
    private fun label(n:AccessibilityNodeInfo)=n.text?.toString().orEmpty()+n.contentDescription?.toString().orEmpty()
    private fun waitFor(name:String, predicate:()->Boolean) { val end=SystemClock.elapsedRealtime()+20000; while(SystemClock.elapsedRealtime()<end) { if(predicate()) { checks+=name; return }; Thread.sleep(150) }; error("UI_TIMEOUT:$name") }
    private fun touch(n:AccessibilityNodeInfo) {
        val r=android.graphics.Rect(); n.getBoundsInScreen(r); check(!r.isEmpty)
        val now=SystemClock.uptimeMillis()
        for(a in listOf(android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP)) {
            val e=android.view.MotionEvent.obtain(now,SystemClock.uptimeMillis(),a,r.exactCenterX(),r.exactCenterY(),0)
            e.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
            android.view.InputEvent::class.java.getMethod("setDisplayId",Int::class.javaPrimitiveType).invoke(e,display)
            check(uiAutomation.injectInputEvent(e,true)); e.recycle(); if(a==0) Thread.sleep(70)
        }
    }
    private fun click(text:String) { touch(nodes().firstOrNull { label(it)==text } ?: error("MISSING:$text")); Thread.sleep(300) }
    private fun reach(text:String) { for(i in 0..25) { if(nodes().any { label(it)==text }) return; nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD); Thread.sleep(220) }; error("NOT_REACHED:$text") }
    override fun onStart() {
        val hub=(targetContext.applicationContext as ZeroApp).container.wechat; val ws=hub.workspace
        val old=hub.current.value; val id="saf_ui_fixture_${java.util.UUID.randomUUID().toString().replace("-","")}"
        val report=File(ws.base,"saf-review-$mode-${format.name}-${if(groups) "groups" else "contacts"}.json")
        val result=Bundle()
        try {
            require(display>0)
            val info=uiAutomation.serviceInfo; info.flags=info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS; info.packageNames=null; uiAutomation.serviceInfo=info
            if(mode=="inspect") {
                val windows=(if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.R) uiAutomation.windowsOnAllDisplays else android.util.SparseArray<List<android.view.accessibility.AccessibilityWindowInfo>>().apply{put(display,uiAutomation.windows)}).get(display).orEmpty()
                File(ws.base,"saf-window-inspect.json").writeText(buildJsonArray { windows.forEach { w -> add(buildJsonObject { put("window",w.id); put("type",w.type); put("title",w.title?.toString().orEmpty()); put("rootPackage",w.root?.packageName?.toString().orEmpty()); put("labels",JsonArray(w.root?.let(::descendants).orEmpty().map { JsonPrimitive(label(it)) })) }) } }.toString())
                result.putString("result","SAF_INSPECTED"); finish(Activity.RESULT_OK,result); return
            }
            picker=targetContext.packageManager.resolveActivity(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(format.mime),android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName ?: error("No document picker")
            ws.dir(id).mkdirs()
            SQLiteDatabase.openOrCreateDatabase(ws.plain(id),null).use { d ->
                d.execSQL("CREATE TABLE rcontact(username TEXT PRIMARY KEY,nickname TEXT,conRemark TEXT,alias TEXT,type INTEGER)")
                for(row in listOf(arrayOf("wxid_saf_a","昵称😀é","备注\t换行\n<&>","=SUM(1,2)"),arrayOf("wxid_saf_b","\u200b","","000123"),arrayOf("wxid_saf_c","长".repeat(160),"_x0041_","@formula"),arrayOf("saf_a@chatroom","群😀","群备注",""),arrayOf("saf_b@chatroom","","",""))) d.execSQL("INSERT INTO rcontact VALUES(?,?,?,?,1)",row)
            }
            ws.writeMeta(AccountMeta(id,decryptedAt=1)); hub.select(id)
            val fields=listOf(ContactField.REMARK,ContactField.ID,ContactField.NICKNAME,ContactField.WECHAT_ID,ContactField.ADDED_AT,ContactField.REAL_NAME_SUFFIX)
            val template=File(ws.dir(id),"export-templates/${if(groups) "groups" else "contacts"}.json").apply { parentFile!!.mkdirs() }
            template.writeText(buildJsonObject { put("fields",JsonArray(fields.map { JsonPrimitive(it.name) })); put("format",format.name); put("txt_header",true) }.toString())
            val launchIntent=Intent(targetContext,ReviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("page","export").putExtra("saf_fixture_root",mode=="save" || mode=="save_probe").putExtra("account",id).putExtra("groups",groups)
            if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) targetContext.startActivity(launchIntent,ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) else targetContext.startActivity(launchIntent)
            waitFor("synthetic_export_loaded") { nodes().any { label(it).contains("共 ${if(groups) 2 else 3} 条") } }
            reach("当前顺序：备注 → wxid / chatroom → 昵称 → 微信号 → 添加时间 → 实名尾字")
            checks+="custom_field_order_loaded"
            reach("预览"); click("预览")
            waitFor("preview_field_order") { nodes().any { label(it)=="remark | id | nickname | wechat_id | added_at | real_name_suffix" } }
            // Dialog may be closed by its explicit button; inspect it in probe output first.
            val dismiss=nodes().firstOrNull { label(it) in listOf("确定","关闭","完成") }
            if(dismiss!=null) touch(dismiss) else {
                val now=SystemClock.uptimeMillis(); for(a in listOf(android.view.KeyEvent.ACTION_DOWN,android.view.KeyEvent.ACTION_UP)) {
                    val e=android.view.KeyEvent(now,SystemClock.uptimeMillis(),a,android.view.KeyEvent.KEYCODE_BACK,0)
                    android.view.InputEvent::class.java.getMethod("setDisplayId",Int::class.javaPrimitiveType).invoke(e,display); check(uiAutomation.injectInputEvent(e,true))
                }
            }
            Thread.sleep(350)
            val save="保存 ${if(groups) 2 else 3} 条至文件…"; reach(save); click(save)
            waitFor("actual_system_picker_opened") { nodes().any { it.packageName?.toString() in setOf(picker,"com.coloros.filemanager") } }
            if(mode=="save" || mode=="save_probe") {
                Thread.sleep(700)
                if(nodes().none { label(it).contains("WeDeep SAF fixture") }) {
                    click("显示根目录")
                    waitFor("fixture_provider_in_roots") { nodes().any { label(it)=="WeDeep SAF fixture" } }
                    click("WeDeep SAF fixture")
                    Thread.sleep(600)
                }
            }
            if(mode=="save") {
                val file=File(ws.base,"saf-review-documents/${if(groups) "groups" else "contacts"}.${format.extension}")
                check(!file.exists()) { "Output already exists; inspect prior run" }
                waitFor("fixture_provider_root") { nodes().any { label(it).contains("WeDeep SAF fixture") } }
                val saveNode=nodes().firstOrNull { it.viewIdResourceName=="com.android.documentsui:id/button1" }
                    ?: nodes().firstOrNull { label(it) in listOf("保存","SAVE","Save") && it.isClickable }
                    ?: error("SAVE_BUTTON_MISSING")
                touch(saveNode)
                waitFor("export_completion") { nodes().any { label(it).contains("成功导出 ${if(groups) 2 else 3} 条") } }
                check(file.isFile && file.length()>0); checks+="saved_document_exists"
                val expected=hub.db(id)!!.contacts(null).filter { it.isGroup==groups }.map { row -> buildJsonObject { fields.forEach { f -> put(f.key,ContactRecord(row.username,row.nickname,row.remark,row.alias,row.isGroup).value(f)) } } }
                File(ws.base,"saf-review-documents/${if(groups) "groups" else "contacts"}-expected.json").writeText(JsonArray(expected).toString())
            }
            if(mode=="cancel") {
                val dir=File(ws.base,"saf-review-documents").apply { mkdirs() }
                val before=dir.listFiles().orEmpty().associate { it.name to it.length() }
                Thread.sleep(650)
                click("取消")
                waitFor("picker_cancel_returns_to_export") { nodes().any { label(it)==save } }
                check(dir.listFiles().orEmpty().associate { it.name to it.length() }==before)
                check(nodes().none { label(it).contains("成功导出") })
                checks+="cancel_created_no_document"
            }
            if(mode=="probe" || mode=="save_probe") {
                File(ws.base,"saf-picker-nodes.json").writeText(buildJsonArray { nodes().forEach { n -> add(buildJsonObject { put("label",label(n)); put("id",n.viewIdResourceName.orEmpty()); put("class",n.className?.toString().orEmpty()); put("click",n.isClickable); put("editable",n.isEditable) }) } }.toString())
            }
            val json=buildJsonObject { put("status",if(mode=="probe" || mode=="save_probe") "PROBE" else "PASS"); put("mode",mode); put("format",format.name); put("groups",groups); put("checks",JsonArray(checks.map(::JsonPrimitive))); put("picker",picker); put("synthetic_only",true); put("saf_saved",mode=="save"); put("debug_initial_uri",mode=="save" || mode=="save_probe") }
            report.writeText(json.toString()); result.putString("result",if(mode=="probe" || mode=="save_probe") "SAF_REVIEW_PROBED" else "SAF_REVIEW_PASSED")
            hub.select(old)
            // Probe retains its synthetic account while the picker is visible for inspection.
            if(mode!="probe" && mode!="save_probe") ws.deleteAccount(id)
            finish(Activity.RESULT_OK,result)
        } catch(e:Exception) {
            report.writeText(buildJsonObject { put("status","FAIL"); put("error","${e.javaClass.simpleName}:${e.message}"); put("checks",JsonArray(checks.map(::JsonPrimitive))); put("labels",JsonArray(nodes().map { JsonPrimitive(label(it)) })); put("fixture",id); put("resolved_picker",picker); put("window_packages",JsonArray((if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.R) uiAutomation.windowsOnAllDisplays else android.util.SparseArray<List<android.view.accessibility.AccessibilityWindowInfo>>().apply{put(display,uiAutomation.windows)}).get(display).orEmpty().map { JsonPrimitive("${it.id}:${it.title}:${it.root?.packageName}") })) }.toString())
            hub.select(old); result.putString("error",e.toString()); finish(Activity.RESULT_CANCELED,result)
        }
    }
}
