package com.dsh.photobak.backup

import android.app.Service
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.dsh.photobak.appContainer
import com.dsh.photobak.domain.run.TriggerPolicy
import com.dsh.photobak.scheduler
import com.dsh.photobak.servicePresence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * 常驻前台服务：监听网络变化与相册变更，触发所有开启「自动备份」的任务。
 *
 * 之所以用前台服务而不是纯 WorkManager：WorkManager 的周期下限是 15 分钟，
 * 且 Doze 下会被大幅延迟，做不到"连上 Wi-Fi 就备份"。
 *
 * P4-c 起本类只保留 Service 生命周期、触发监听与暂停/继续/停止控制；
 * 通知在 [BackupNotifier]、批次执行在 [BatchController]、门禁/调度在 [BackupScheduler]、
 * 进程内存在状态在 [ServicePresence]（均在容器/App 侧持有，不再有静态可变字段）。
 */
class BackupService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 容器持有的运行协调器（实时状态 / 暂停闸门 / 停止闩锁），替代 v1 的全局 `RunStatus`。 */
    private val runCtl get() = applicationContext.appContainer.run

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs get() = applicationContext.appContainer.logs

    private val presence get() = applicationContext.servicePresence

    private val notifierLazy = lazy { BackupNotifier(applicationContext, runCtl, logs) }
    private val notifier by notifierLazy
    private val batchesLazy = lazy { BatchController(applicationContext, scope, notifier) }
    private val batches by batchesLazy
    private val controlsLazy = lazy { RunController(applicationContext, batches, notifier) }
    private val controls by controlsLazy

    /**
     * 相册变更防抖：连拍/录像会连续触发 onChange，必须等到一段时间
     * 没有新变化再开跑，避免把写入中的半成品照片/视频传上去。
     */
    private var photoDebounce: Runnable? = null

    /** 上一次回调时是否处在 Wi-Fi 上；只用来识别"刚连上"这个边沿。 */
    private var wasOnWifi = false

    /**
     * 服务启动瞬间，系统会把"当前网络可用"回调一次——这不是变化。
     * 把它当成 Wi-Fi 连上/网络可用事件，就会抢在「打开 App 自动执行」之前跑一轮，
     * 早期日志里只看到「网络可用」、看不到「自动执行」就是这个原因。
     *
     * 只在宽限期内跳过这一次；宽限期外的一律视为真实变化（含"启动时离线、
     * 随后真的连上"这种必须触发的情况）。
     */
    private var skipStartupNetworkEvent = false
    private var createdAt = 0L

    /** 启动阶段未能进入前台：标记后不再处理任何业务，并在 onStartCommand 里继续自停。 */
    private var startupAborted = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private val connectivity: ConnectivityManager by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (skipStartupNetworkEvent) {
                skipStartupNetworkEvent = false
                if (SystemClock.elapsedRealtime() - createdAt < STARTUP_NETWORK_GRACE_MS) return
            }
            batches.maybeRun("网络可用")
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            // 这个回调会因为信号强度变化而高频触发（同一张 Wi-Fi 上几十秒一次）。
            // 只在"从非 Wi-Fi 变为 Wi-Fi"的边沿触发备份，否则会退化成每 20 秒
            // 全量扫描一次媒体库，既费电又刷日志。
            // wasOnWifi 在 onCreate 里已按当前状态预置，启动时的首次回调不会误判成边沿。
            val onWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val justConnected = onWifi && !wasOnWifi
            wasOnWifi = onWifi
            if (justConnected) batches.maybeRun("Wi-Fi 已连接")
        }
    }

    private val mediaObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            // 防抖：每次变化都重新计时，安静一段时间后才真正触发
            val previous = photoDebounce
            if (previous != null) mainHandler.removeCallbacks(previous)
            if (previous == null) {
                logs.log("相册有新内容：等待 ${PHOTO_DEBOUNCE_MS / 1000} 秒无新变化后再触发自动备份")
            }
            val task = Runnable {
                photoDebounce = null
                batches.maybeRun("相册有新内容")
            }
            photoDebounce = task
            mainHandler.postDelayed(task, PHOTO_DEBOUNCE_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        presence.cancelPendingStop()
        // 前台服务启动属于"一步失败就致命"的环节（缺权限、通知渠道异常等会抛
        // SecurityException / RemoteServiceException 直接打崩进程），这里兜住并自停。
        // 必须真的 stopSelf：只 return 的话服务仍处于"已 startForegroundService 但
        // 未进入前台"状态，系统 5 秒后会抛 ForegroundServiceDidNotStartInTimeException 杀进程。
        if (!ensureForeground()) {
            startupAborted = true
            logs.log("前台服务未能进入前台，已主动停止服务")
            stopSelf()
            return
        }
        presence.alive = true

        // 预置网络基线：注册回调会立刻收到一次"当前状态"，先把已知状态写进
        // wasOnWifi，后续才算得出真正的"刚连上 Wi-Fi"边沿。
        createdAt = SystemClock.elapsedRealtime()
        skipStartupNetworkEvent = connectivity.activeNetwork != null
        wasOnWifi = runCatching {
            connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.getOrDefault(false)

        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
            .onFailure { logs.log("网络监听注册失败：${it.message}") }

        runCatching {
            contentResolver.registerContentObserver(
                MediaStore.Files.getContentUri("external"),
                true,
                mediaObserver
            )
        }.onFailure { logs.log("媒体监听注册失败：${it.message}") }

        logs.log("后台服务已启动")
    }

    /**
     * 把服务推进前台，并记录真正成功的时刻（供 [com.dsh.photobak.util.FgsStopGuard] 判定停止时机）。
     *
     * 必须幂等：onCreate 调一次、onStartCommand 再兜底一次。系统要求
     * startForegroundService() 后约 5 秒内 startForeground，如果 onCreate 里那次
     * 因瞬时异常失败而只 stopSelf，系统仍按"超时未进入前台"杀进程。
     */
    private fun ensureForeground(): Boolean {
        val ok = notifier.ensureForeground(this)
        if (ok) presence.markForegroundReady()
        return ok
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // onCreate 里已经启动失败并 stopSelf 了：不重试、不处理业务，只确保停下。
        if (startupAborted) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 兜底：若 onCreate 后前台状态丢失，这里再试一次。
        if (presence.foregroundReadyAt <= 0L && !ensureForeground()) {
            startupAborted = true
            logs.log("前台服务仍未进入前台，已主动停止服务")
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_RUN_PROFILE -> {
                val profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
                val full = intent.getBooleanExtra(EXTRA_FULL, false)
                batches.maybeRun(
                    trigger = if (full) TriggerPolicy.TRIGGER_MANUAL_FULL else TriggerPolicy.TRIGGER_MANUAL,
                    force = true,
                    profileIds = listOfNotNull(profileId),
                    forceAll = full,
                    manual = true,
                )
            }
            ACTION_RUN_BATCH -> {
                val ids = intent.getStringArrayListExtra(EXTRA_PROFILE_IDS).orEmpty()
                if (ids.isEmpty()) {
                    batches.maybeRun(TRIGGER_ON_APP_OPEN, force = true)
                } else {
                    val trigger = intent.getStringExtra(EXTRA_TRIGGER) ?: TRIGGER_ON_APP_OPEN
                    batches.maybeRun(
                        trigger = trigger,
                        force = true,
                        profileIds = ids,
                        manual = TriggerPolicy.isManual(trigger),
                    )
                }
            }
            ACTION_RUN_ALL -> batches.maybeRun(TriggerPolicy.TRIGGER_MANUAL, force = true, manual = true)
            ACTION_PAUSE -> controls.pause()
            ACTION_RESUME -> controls.resume()
            ACTION_STOP -> controls.stop()
            ACTION_NETWORK_RESTORE -> {
                // 门禁已在 BackupScheduler 里判过可达；这里只管恢复后跑一轮。
                batches.maybeRun(intent.getStringExtra(EXTRA_TRIGGER) ?: "网络恢复", force = true)
            }
            else -> {
                // 纯保活启动（开机 / 用户打开开关 / 系统重建）：先过门禁。
                // 连不到服务器就不留在后台；手动点执行走上面的 action 分支，不受门禁影响。
                // GATE_CHECKED 由调度器自己拉起时带上，避免门禁→start→门禁的递归。
                if (intent?.getBooleanExtra(EXTRA_GATE_CHECKED, false) != true) {
                    scheduler.onNetworkChanged(this, "服务启动", triggerBackup = false)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        presence.alive = false
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        runCatching { contentResolver.unregisterContentObserver(mediaObserver) }
        photoDebounce = null
        mainHandler.removeCallbacksAndMessages(null)
        if (batchesLazy.isInitialized()) batches.cancelScheduled()
        if (controlsLazy.isInitialized()) controls.cancelScheduled()
        // 暂停中的执行协程挂起在闸门上：服务被停止（关开关 / 网络断开 / 空闲自停）时
        // 必须唤醒它并中止，否则会留下永远不结束的协程与「进行中」记录。
        if (runCtl.abortPaused()) {
            logs.log("后台服务已停止：暂停中的备份将中止")
        }
        runCtl.clearQueued()
        scope.cancel()
        logs.log("后台服务已停止")
        super.onDestroy()
    }

    companion object {
        const val ACTION_RUN_ALL = "com.dsh.photobak.action.RUN_ALL"
        const val ACTION_RUN_PROFILE = "com.dsh.photobak.action.RUN_PROFILE"
        const val ACTION_RUN_BATCH = "com.dsh.photobak.action.RUN_BATCH"

        /** 网络恢复后由 BackupScheduler 拉起，跑一轮自动备份。 */
        const val ACTION_NETWORK_RESTORE = "com.dsh.photobak.action.NETWORK_RESTORE"

        /** 手动暂停 / 继续 / 停止（首页按钮与通知栏 action 共用）。 */
        const val ACTION_PAUSE = "com.dsh.photobak.action.PAUSE"
        const val ACTION_RESUME = "com.dsh.photobak.action.RESUME"
        const val ACTION_STOP = "com.dsh.photobak.action.STOP"
        const val EXTRA_PROFILE_ID = "profile_id"
        const val EXTRA_PROFILE_IDS = "profile_ids"
        const val EXTRA_TRIGGER = "trigger"

        /** 内部标记：本次启动已经过门禁判定，onStartCommand 不要重复判门禁。 */
        const val EXTRA_GATE_CHECKED = "gate_checked"

        /** 「上传全部文件」：忽略增量索引。 */
        const val EXTRA_FULL = "full_scan"

        /** 历史记录里展示的触发来源，别写成"手动"——用户会以为是自己去点的。 */
        const val TRIGGER_ON_APP_OPEN = "打开 App"

        /** 首页「一键执行」按钮：显式跑所有已开启的任务（手动，不看触发条件）。 */
        const val TRIGGER_RUN_ALL = TriggerPolicy.TRIGGER_RUN_ALL

        /** 刚在任务编辑页勾上「打开 App 时自动执行」时立即跑的那一次。 */
        const val TRIGGER_ON_ENABLE = "开启自动执行"

        /** 相册变更防抖：60 秒无新变化才自动备份（连拍/视频写入期间不会触发半成品上传）。 */
        private const val PHOTO_DEBOUNCE_MS = 60_000L

        /** 服务启动后多久内收到的"网络可用"仍算现状回调，超出就是真实变化。 */
        private const val STARTUP_NETWORK_GRACE_MS = 3_000L

        /**
         * 统一停止入口：若仍在 FGS 启动保护窗口内，延迟到窗口结束再停。
         * 所有门禁 / 空闲 / 用户关闭都走这里，不再直接 stopService。
         */
        fun stop(context: Context) {
            context.servicePresence.stop(context)
        }

        fun start(context: Context) {
            context.servicePresence.cancelPendingStop()
            ContextCompat.startForegroundService(
                context,
                Intent(context, BackupService::class.java)
            )
        }

        /** 执行指定的一份配置；[full] 为真时忽略增量索引重传全部文件。 */
        fun startProfile(context: Context, profileId: String, full: Boolean = false) {
            context.servicePresence.cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).apply {
                action = ACTION_RUN_PROFILE
                putExtra(EXTRA_PROFILE_ID, profileId)
                putExtra(EXTRA_FULL, full)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * 一次请求执行若干份配置（按 id）。
         *
         * 合并成一次请求是关键：逐个 [startProfile] 时，服务可能已经被先到的请求
         * 占住（`running`），后面的会被当成重复调用忽略——「打开 App 自动执行」
         * 早期就是这么丢的。
         */
        fun startBatch(context: Context, profileIds: List<String>, trigger: String) {
            if (profileIds.isEmpty()) return
            context.servicePresence.cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).apply {
                action = ACTION_RUN_BATCH
                putStringArrayListExtra(EXTRA_PROFILE_IDS, ArrayList(profileIds))
                putExtra(EXTRA_TRIGGER, trigger)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** 门禁已判定可达后的纯保活启动，跳过 onStartCommand 的重复门禁判定。 */
        fun startAfterGateCheck(context: Context) {
            context.servicePresence.cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).apply {
                putExtra(EXTRA_GATE_CHECKED, true)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** 网络恢复：拉起服务并立刻跑一轮自动备份。 */
        fun startForNetwork(context: Context, trigger: String = "网络恢复") {
            context.servicePresence.cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).apply {
                action = ACTION_NETWORK_RESTORE
                putExtra(EXTRA_TRIGGER, trigger)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** 手动暂停当前任务（首页任务卡按钮）。 */
        fun requestPause(context: Context) {
            context.servicePresence.cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).setAction(ACTION_PAUSE)
            ContextCompat.startForegroundService(context, intent)
        }

        /** 继续被暂停的任务（首页任务卡按钮）。 */
        fun requestResume(context: Context) {
            context.servicePresence.cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).setAction(ACTION_RESUME)
            ContextCompat.startForegroundService(context, intent)
        }

        /** 停止当前这一轮（顶部按钮 / 通知栏 action）。 */
        fun requestStop(context: Context) {
            context.servicePresence.cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).setAction(ACTION_STOP)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
