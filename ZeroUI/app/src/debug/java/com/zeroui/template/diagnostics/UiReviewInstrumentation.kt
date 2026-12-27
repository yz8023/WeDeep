package com.zeroui.template.diagnostics

import android.app.Activity
import android.app.ActivityOptions
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import com.zeroui.template.ZeroApp
import java.io.File

/** Visits only this test package's explicitly selected display; never dumps other app nodes. */
class UiReviewInstrumentation : Instrumentation() {
    private var options = Bundle()
    override fun onCreate(arguments: Bundle?) { options = arguments ?: Bundle(); start() }
    private val checks = mutableListOf<String>()
    private fun descendants(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = buildList {
        add(node)
        for(i in 0 until node.childCount) node.getChild(i)?.let { addAll(descendants(it)) }
    }
    private fun nodes(display: Int): List<AccessibilityNodeInfo> =
        (if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.R) uiAutomation.windowsOnAllDisplays else android.util.SparseArray<List<android.view.accessibility.AccessibilityWindowInfo>>().apply{put(display,uiAutomation.windows)}).get(display).orEmpty().flatMap { window ->
            window.root?.takeIf { it.packageName?.toString() == "app.wedeep.test" }?.let(::descendants).orEmpty()
        }
    private fun waitFor(display: Int,description: String,predicate: (List<AccessibilityNodeInfo>) -> Boolean) {
        val end = SystemClock.elapsedRealtime()+15000
        while(SystemClock.elapsedRealtime()<end) {
            if(predicate(nodes(display))) { checks += description; return }
            Thread.sleep(200)
        }
        error("UI_CHECK_TIMEOUT:$description")
    }
    private fun label(node: AccessibilityNodeInfo) = node.text?.toString().orEmpty()+node.contentDescription?.toString().orEmpty()
    private fun click(display: Int,text: String) {
        val node = nodes(display).firstOrNull { label(it) == text } ?: error("MISSING_ACTION:$text")
        var current: AccessibilityNodeInfo? = node
        repeat(5) {
            val candidate = current ?: return@repeat
            if(candidate.isClickable && candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            current = candidate.parent
        }
        error("CLICK_FAILED:$text")
    }
    private fun launch(page: String,groups: Boolean,display: Int) {
            val launchIntent=Intent(targetContext,ReviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("page",page).putExtra("groups",groups)
        if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) targetContext.startActivity(launchIntent,ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) else targetContext.startActivity(launchIntent)
    }
    override fun onStart() {
        val result = Bundle()
        val hub = (targetContext.applicationContext as ZeroApp).container.wechat
        val report = File(hub.workspace.base,"ui-review-result.json")
        val display = options.getString("display")?.toIntOrNull() ?: 0
        try {
            require(display > 0) { "Explicit virtual display required" }
            val service = uiAutomation.serviceInfo
            service.flags = service.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            uiAutomation.serviceInfo = service
            launch("export",false,display)
            waitFor(display,"contacts_page_loaded") { list -> list.any { label(it).contains("导出联系人 wxid") } && list.any { label(it).contains("共 67 条") } }
            waitFor(display,"formats_and_fields_visible") { list -> list.any { label(it).contains("文件格式") } && list.any { label(it).contains("字段选择与顺序") } }
            var previewFound = false
            repeat(6) {
                if(!previewFound) {
                    if(nodes(display).any { label(it) == "预览" }) { previewFound = true }
                    else nodes(display).firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    Thread.sleep(300)
                }
            }
            check(previewFound) { "PREVIEW_NOT_REACHED" }
            click(display,"预览")
            waitFor(display,"preview_dialog_open") { list -> list.any { label(it).contains("导出预览") } && list.any { label(it).contains("字段顺序与实际文件一致") } }
            launch("export",true,display)
            waitFor(display,"groups_page_loaded") { list -> list.any { label(it).contains("导出群聊 chatroom") } && list.any { label(it).contains("共 14 条") } }
            launch("chat",false,display)
            waitFor(display,"chat_toolbar_and_date_visible") { list -> list.any { label(it) == "日期" } && list.any { label(it).contains("搜索当前会话") } }
            val json = "{\"status\":\"PASS\",\"display\":$display,\"checks\":[${checks.joinToString { "\"$it\"" }}],\"scope\":\"test_package_only\",\"saf_saved\":false}"
            report.writeText(json+"\n"); result.putString("result",json)
            finish(Activity.RESULT_OK,result)
        } catch(e: Exception) {
            val error = "${e.javaClass.simpleName}:${e.message}".replace('"','\'')
            report.writeText("{\"status\":\"FAIL\",\"error\":\"$error\",\"passed_checks\":${checks.size}}\n")
            result.putString("error",error)
            finish(Activity.RESULT_CANCELED,result)
        }
    }
}
