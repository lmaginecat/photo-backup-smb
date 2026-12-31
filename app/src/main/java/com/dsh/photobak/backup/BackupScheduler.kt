package com.dsh.photobak.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.dsh.photobak.appContainer
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.util.ReachabilityGate
import com.dsh.photobak.util.SmbReachability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 备份调度器：合并 v1 `NetworkGate`（可达性门禁 / 网络监听 / 恢复任务）与
 * `App.onCreate` 里的 WorkManager 注册（周期兜底、15 分钟保活、定时窗口）。
 *
 * 由 [com.dsh.photobak.App] 持有（`Context.scheduler`），不再使用带可变静态字段的 object：
 * - [install]：App 启动时注册周期 Work、恢复保活 Work、定时窗口 Work 与网络监听；
 * - [onNetworkChanged]：网络边沿触发，可达则拉起服务并跑一轮，不可达则停服务；
 * - [evaluateIdle]：批次跑完后的空闲检查，只判存活、不重复触发备份；
 * - [isReachable]：探测当前网络能否连到备份服务器（结果带 TTL 缓存）；
 * - 手动点「立即执行」不经过本门禁（用户点了必须有反馈，失败也要写进记录）。
 */
class BackupScheduler(context: Context) {

    private val appContext: Context = context.applicationContext
    private val logs get() = appContext.appContainer.logs

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gate = ReachabilityGate()
    private var watchedHost: String = ""

    @Volatile
    private var wasReachable: Boolean? = null

    private var appWatcherInstalled = false

    /**
     * App 启动时调用：注册周期兜底、网络恢复保活、定时窗口与进程内网络监听。
     * 每一步独立兜底，失败只记日志，不影响 App 启动。
     */
    fun install() {
        runCatching { schedulePeriodicWork() }
            .onFailure { logs.log("周期任务注册失败：${it.javaClass.simpleName} ${it.message}") }
        runCatching { scheduleRestoreWork() }
            .onFailure { logs.log("网络恢复任务注册失败：${it.javaClass.simpleName} ${it.message}") }
        // 自定义定时窗口：按各任务配置排下一次窗口开始的 Work
        runCatching { ScheduleWorker.ensureScheduled(appContext) }
            .onFailure { logs.log("定时窗口注册失败：${it.javaClass.simpleName} ${it.message}") }
        // 进程存活期间由 NetworkCallback 即时感知网络断开/恢复；进程被杀后靠 RestoreWorker 兜底
        runCatching { installAppWatcher(appContext) }
            .onFailure { logs.log("网络监听安装失败：${it.javaClass.simpleName} ${it.message}") }
    }

    /** 周期兜底任务：每 6 小时在非计费网络下尝试一次（由 BackupWorker 执行）。 */
    private fun schedulePeriodicWork() {
        val request = PeriodicWorkRequestBuilder<BackupWorker>(6, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .build()
            )
            .build()

        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    /**
     * 服务存活兜底：每 15 分钟检查一次（WorkManager 最小周期）。
     * 只负责「可达时把不在的服务拉起来」，**不触发备份**（否则每 15 分钟空跑一轮、
     * 历史记录会被刷爆）；真正的网络恢复边沿由一次性 RestoreWorker 触发一轮备份。
     * 开关没开时 RestoreWorker 直接跳过，不产生任何备份。
     */
    private fun scheduleRestoreWork() {
        val request = PeriodicWorkRequestBuilder<RestoreWorker>(15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
            RESTORE_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    /** 探测当前网络能否连到备份服务器；结果带 TTL 缓存，避免信号抖动时反复建连接。 */
    suspend fun isReachable(context: Context): Boolean {
        val app = context.applicationContext
        val host = ConfigStore(app).loadConnection().host
        if (host != watchedHost) {
            gate.invalidate()
            watchedHost = host
        }
        return withContext(Dispatchers.IO) {
            gate.isReachable(host, SystemClock.elapsedRealtime()) { SmbReachability.probe(it) }
        }
    }

    /**
     * 网络发生变化：先探测，再决定拉起还是停掉服务。
     * [triggerBackup] 为 false 时只判存活（空闲检查用），不再触发新一轮备份。
     */
    fun onNetworkChanged(context: Context, trigger: String, triggerBackup: Boolean = true) {
        scope.launch {
            val app = context.applicationContext
            val config = ConfigStore(app)
            val reachable = isReachable(app)
            wasReachable = reachable

            when (SmbReachability.decide(config.serviceEnabled, reachable)) {
                SmbReachability.Decision.START -> {
                    // startForegroundService 是幂等的：服务已在跑时只会走 onStartCommand，
                    // 不会重复 onCreate，也不会重复注册网络回调。
                    try {
                        if (triggerBackup) {
                            BackupService.startForNetwork(app, trigger)
                        } else {
                            // 门禁已判过可达：带标记启动，避免 onStartCommand 再走一次门禁
                            BackupService.startAfterGateCheck(app)
                        }
                    } catch (t: Throwable) {
                        // Android 12+ 后台拉起前台服务有限制，失败时退化为直接跑一轮备份
                        // （WorkManager 的执行上下文通常允许，个别 ROM 仍会拦）。
                        app.appContainer.logs.log("恢复后台服务失败：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
                    }
                }

                SmbReachability.Decision.KEEP_OFF -> {
                    val reason = if (!config.serviceEnabled) "后台自动备份未开启" else "连不到备份服务器"
                    app.appContainer.logs.log("后台服务不存活（$trigger）：$reason")
                    BackupService.stop(app)
                    // 挂一个「等网络恢复」的一次性任务：即使进程随后被杀，
                    // WorkManager 仍会在重新联网时执行，真正做到无需 App 常驻的自动恢复。
                    scheduleRestoreOnReconnect(app)
                }
            }
        }
    }

    /** 批次结束后的空闲检查：用户关了开关或网络断开时把服务停掉。 */
    fun evaluateIdle(context: Context, trigger: String) {
        scope.launch {
            val app = context.applicationContext
            val config = ConfigStore(app)
            if (!config.serviceEnabled) {
                app.appContainer.logs.log("后台服务空闲自停（$trigger）：开关已关闭")
                BackupService.stop(app)
                return@launch
            }
            val reachable = isReachable(app)
            if (!reachable) {
                app.appContainer.logs.log("后台服务空闲自停（$trigger）：连不到备份服务器")
                BackupService.stop(app)
                scheduleRestoreOnReconnect(app)
            }
        }
    }

    /**
     * 挂一个带 CONNECTED 约束的一次性任务：网络断开期间它不执行，
     * 一旦系统判定网络恢复就立刻跑 RestoreWorker，探测可达后拉起服务。
     * 用 REPLACE 覆盖旧实例，避免网络反复抖动时堆积一堆等待任务。
     */
    fun scheduleRestoreOnReconnect(context: Context) {
        val app = context.applicationContext
        if (!ConfigStore(app).serviceEnabled) return
        // 这是真实的「断开后重连」边沿（与 15 分钟周期保活不同），可达时要跑一轮备份
        val request = OneTimeWorkRequestBuilder<RestoreWorker>()
            .setInputData(
                workDataOf(
                    RestoreWorker.KEY_TRIGGER_BACKUP to true,
                    RestoreWorker.KEY_TRIGGER to "网络恢复",
                )
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            RESTORE_ON_RECONNECT,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    /**
     * App 进程存活期间的网络监听：网络断开立刻停服务；重新连上且可达时恢复。
     * 进程被系统杀掉后这条监听失效，由 [RestoreWorker] 的周期任务兜底。
     */
    fun installAppWatcher(context: Context) {
        if (appWatcherInstalled) return
        val app = context.applicationContext
        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        appWatcherInstalled = true

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onNetworkChanged(app, "网络恢复")
            }

            override fun onLost(network: Network) {
                // 网络都没了就不必再探测：直接停，省一次 1.5s 的超时等待
                wasReachable = false
                app.appContainer.logs.log("网络已断开，后台服务休眠")
                BackupService.stop(app)
                // 挂「等 CONNECTED」的一次性任务：进程随后被杀也能在联网时恢复
                scheduleRestoreOnReconnect(app)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                // 信号强度变化会高频触发，只在「从不可达变成可达」的边沿恢复
                val onWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                if (onWifi && wasReachable == false) onNetworkChanged(app, "Wi-Fi 重新可达")
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onFailure { app.appContainer.logs.log("App 网络监听注册失败：${it.message}") }
    }

    companion object {
        private const val RESTORE_ON_RECONNECT = "restore-on-reconnect"
        private const val PERIODIC_WORK_NAME = "periodic-backup"
        private const val RESTORE_WORK_NAME = "network-restore"
    }
}
