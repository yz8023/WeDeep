package com.zeroui.template.wechat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.zeroui.template.ZeroApp
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Application-owned foreground work, not a detached app_process child. No chat or account identifiers in notifications. */
class DataTaskService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var cancelled = false
    companion object {
        private const val CHANNEL = "wedeep-local-data"
        private const val NOTIFICATION = 1801
        private val state = MutableStateFlow(DataTaskState())
        val status = state.asStateFlow()
        fun start(context: Context, accounts: List<String>) {
            require(accounts.isNotEmpty())
            val intent = Intent(context, DataTaskService::class.java).putStringArrayListExtra("accounts", ArrayList(accounts))
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }
        fun cancel(context: Context) { context.startService(Intent(context, DataTaskService::class.java).setAction("cancel")) }
    }
    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL, "本机数据任务", NotificationManager.IMPORTANCE_LOW))
        val intent = PendingIntent.getService(this, 1, Intent(this, DataTaskService::class.java).setAction("cancel"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("WeDeep 本机数据处理")
            .setContentText(text).setOngoing(true).addAction(Notification.Action.Builder(null, "取消", intent).build()).build()
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") { cancelled = true; return START_NOT_STICKY }
        if (job?.isActive == true) return START_NOT_STICKY
        val accounts = intent?.getStringArrayListExtra("accounts")?.distinct().orEmpty()
        if (accounts.isEmpty()) { stopSelf(); return START_NOT_STICKY }
        startForeground(NOTIFICATION, notification("正在创建一致性备份"))
        cancelled = false
        state.value = DataTaskState(running = true, total = accounts.size)
        val hub = (application as ZeroApp).container.wechat
        job = scope.launch {
            var done = 0; val failures = mutableListOf<String>()
            try {
                hub.workspace.writableDirectory(hub.workspace.base)
                val lockFile = File(hub.workspace.base, "data-task.lock")
                java.io.RandomAccessFile(lockFile, "rw").use { lock ->
                    lock.channel.tryLock().use { held ->
                        check(held != null) { "Task already running" }
                        // A prior nonterminal journal belongs to a dead previous task under this same lock.
                        hub.workspace.backupRoot.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }.forEach { backup ->
                            val f = File(backup, "STATE")
                            if (f.isFile && f.readText().trim() !in listOf("COMPLETE", "CANCELLED", "INTERRUPTED") && !f.readText().startsWith("FAILED:")) f.writeText("INTERRUPTED\n")
                        }
                        for ((index, id) in accounts.withIndex()) {
                            if (cancelled) break
                            hub.root.pullCredentials(id, hub.workspace)
                            val backup = SnapshotBackup(hub.root, hub.workspace)
                            val ok = backup.capture(id, { cancelled }) { phase, count, total ->
                                state.value = DataTaskState(true, index, accounts.size, phase, count, total, failures.toList())
                                getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification("${index + 1}/${accounts.size} · $phase"))
                            }
                            if (ok && !cancelled) {
                                val result = hub.service.prepare(id, force = true, cancelled = { cancelled })
                                if (result is PrepareResult.Ready) done++ else failures += (result as PrepareResult.Failed).reason.name
                            } else failures += backup.lastFailure.ifBlank { "SNAPSHOT_FAILED" }
                        }
                    }
                }
            } catch (e: Exception) {
                failures += "${e.javaClass.simpleName}@${state.value.phase.ifBlank { "START" }}"
                runCatching { File(hub.workspace.base,"data-task-failure.private.txt").writeText(e.stackTraceToString()) }
            }
            finally {
                hub.invalidate()
                val ready = accounts.firstOrNull { hub.workspace.readMeta(it)?.decryptedAt?.let { t -> t > 0 } == true }
                if (hub.current.value == null && ready != null) hub.select(ready)
                state.value = DataTaskState(false, done, accounts.size, if (cancelled) "CANCELLED" else if(failures.isNotEmpty()) state.value.phase.ifBlank { "START" } else "FINISHED", failures = failures)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { cancelled = true; scope.cancel(); super.onDestroy() }
}

data class DataTaskState(val running: Boolean = false, val done: Int = 0, val total: Int = 0,
                         val phase: String = "", val filesDone: Int = 0, val filesTotal: Int = 0,
                         val failures: List<String> = emptyList())
