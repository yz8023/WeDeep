package com.zeroui.template.diagnostics

import android.app.Instrumentation
import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import java.io.File

/** Debug-only driver starts the same service used by the UI. No components are exported. */
class SnapshotInstrumentation : Instrumentation() {
    private var options = Bundle()
    override fun onCreate(arguments: Bundle?) { options = arguments ?: Bundle(); start() }
    override fun onStart() {
        val result = Bundle()
        try {
            val hub = (targetContext.applicationContext as ZeroApp).container.wechat
            check(hub.root.isAvailable()) { "ROOT_PENDING" }
            val accounts = hub.root.discoverAccounts()
            val selected = accounts.firstOrNull { hub.workspace.readMeta(it.id)?.decryptedAt?.let { t -> t > 0 } == true } ?: accounts.last()
            DataTaskService.start(targetContext, listOf(selected.id))
            val deadline = SystemClock.elapsedRealtime() + 20 * 60 * 1000
            var observed = false
            while (SystemClock.elapsedRealtime() < deadline) {
                val state = DataTaskService.status.value
                if (state.running) observed = true
                if (observed && !state.running) {
                    check(state.failures.isEmpty()) { "SNAPSHOT_FAILURE:${state.failures}" }
                    val meta = hub.workspace.readMeta(selected.id)!!
                    check(meta.messageCount > 0)
                    check(hub.db(selected.id)!!.sessions().isNotEmpty())
                    result.putString("result", "FOREGROUND_SNAPSHOT_DECRYPT_PASSED")
                    File(hub.workspace.base, "snapshot-instrumentation-result.json").writeText("{\"snapshot\":\"passed\",\"message_count\":${meta.messageCount},\"instances\":${hub.root.discoverInstances().size},\"live_database_written\":false}")
                    finish(Activity.RESULT_OK, result); return
                }
                Thread.sleep(500)
            }
            error("OBSERVATION_TIMEOUT")
        } catch (e: Exception) {
            result.putString("error", "${e.javaClass.simpleName}:${e.message}")
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
