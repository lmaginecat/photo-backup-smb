package com.dsh.photobak.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.dsh.photobak.R
import com.dsh.photobak.appContainer
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.ui.MainActivity
import com.dsh.photobak.util.FgsStopGuard
import com.dsh.photobak.util.text
import com.dsh.photobak.domain.run.TriggerPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 常驻前台服务：监听网络变化与相册变更，触发所有开启「自动备份」的任务。
 *
 * 之所以用前台服务而不是纯 WorkManager：WorkManager 的周期下限是 15 分钟，
 * 且 Doze 下会被大幅延迟，做不到"连上 Wi-Fi 就备份"。
 */
class BackupService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 容器持有的运行协调器（实时状态 / 暂停闸门 / 停止闩锁），替代 v1 的全局 `RunStatus`。 */
    private val runCtl
        get() = applicationContext.appContainer.run

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs
        get() = applicationContext.appContainer.logs

    @Volatile
    private var running = false

    @Volatile
    private var lastTriggerAt = 0L

    /** 被节流的事件是否需要稍后补跑一次。 */
    private var debounceScheduled = false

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

    /** 服务正在跑时进来的显式请求，排队到下一批，不再静默丢弃。 */
    private val pending = TriggerQueue()

    /** 单次上限没传完时的连续续传轮数，防止异常场景下无限循环。 */
    private var chainRounds = 0

    /** 上一次推通知栏进度的时刻，用于节流。 */
    private var lastProgressNotifyAt = 0L

    /** 最近一次进度文案：暂停/继续时通知栏要显示它，而不是退回模糊的状态文字。 */
    private var lastProgressText = ""

    /**
     * 通知栏状态锁：进度回调在 IO 线程、暂停/继续在主线程，二者都会写同一条通知。
     * 不加锁时可能出现「刚点了暂停，被一条在途的进度回调覆盖回『备份中…』」。
     * 先改状态（RunCoordinator）再进锁渲染，保证锁内读到的 paused 一定是最新值。
     */
    private val notificationLock = Any()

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
            maybeRun("网络可用")
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            // 这个回调会因为信号强度变化而高频触发（同一张 Wi-Fi 上几十秒一次）。
            // 只在"从非 Wi-Fi 变为 Wi-Fi"的边沿触发备份，否则会退化成每 20 秒
            // 全量扫描一次媒体库，既费电又刷日志。
            // wasOnWifi 在 onCreate 里已按当前状态预置，启动时的首次回调不会误判成边沿。
            val onWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val justConnected = onWifi && !wasOnWifi
            wasOnWifi = onWifi
            if (justConnected) maybeRun("Wi-Fi 已连接")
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
                maybeRun("相册有新内容")
            }
            photoDebounce = task
            mainHandler.postDelayed(task, PHOTO_DEBOUNCE_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        cancelPendingStop()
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
        alive = true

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
     * 把服务推进前台，并记录真正成功的时刻（供 [FgsStopGuard] 判定停止时机）。
     *
     * 必须幂等：onCreate 调一次、onStartCommand 再兜底一次。系统要求
     * startForegroundService() 后约 5 秒内 startForeground，如果 onCreate 里那次
     * 因瞬时异常失败而只 stopSelf，系统仍按"超时未进入前台"杀进程——崩溃日志里
     * ForegroundServiceDidNotStartInTimeException 就是这个路径。这里给两次机会。
     */
    private fun ensureForeground(): Boolean = try {
        createChannel()
        startForegroundCompat(
            buildNotification(
                getString(R.string.notif_idle_title),
                getString(R.string.notif_idle_text)
            )
        )
        foregroundReadyAt = SystemClock.elapsedRealtime()
        true
    } catch (t: Throwable) {
        logs.log("前台服务启动失败：${t.javaClass.simpleName} ${t.message}")
        false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // onCreate 里已经启动失败并 stopSelf 了：不重试、不处理业务，只确保停下。
        if (startupAborted) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 兜底：若 onCreate 后前台状态丢失，这里再试一次。
        // 仍失败就主动 stopSelf——一个没进前台的服务既不能跑业务，也不能留着等
        // 系统 5 秒超时后杀进程；不成功就不处理业务 action。
        if (foregroundReadyAt <= 0L && !ensureForeground()) {
            startupAborted = true
            logs.log("前台服务仍未进入前台，已主动停止服务")
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_RUN_PROFILE -> {
                val profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
                val full = intent.getBooleanExtra(EXTRA_FULL, false)
                maybeRun(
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
                    maybeRun(TRIGGER_ON_APP_OPEN, force = true)
                } else {
                    val trigger = intent.getStringExtra(EXTRA_TRIGGER) ?: TRIGGER_ON_APP_OPEN
                    maybeRun(
                        trigger = trigger,
                        force = true,
                        profileIds = ids,
                        manual = TriggerPolicy.isManual(trigger),
                    )
                }
            }
            ACTION_RUN_ALL -> maybeRun(TriggerPolicy.TRIGGER_MANUAL, force = true, manual = true)
            ACTION_PAUSE -> pauseRun()
            ACTION_RESUME -> resumeRun()
            ACTION_STOP -> stopRun()
            ACTION_NETWORK_RESTORE -> {
                // 门禁已在 NetworkGate 里判过可达；这里只管恢复后跑一轮。
                maybeRun(intent.getStringExtra(EXTRA_TRIGGER) ?: "网络恢复", force = true)
            }
            else -> {
                // 纯保活启动（开机 / 用户打开开关 / 系统重建）：先过门禁。
                // 连不到服务器就不留在后台；手动点执行走上面的 action 分支，不受门禁影响。
                // GATE_CHECKED 由 NetworkGate 自己拉起时带上，避免门禁→start→门禁的递归。
                if (intent?.getBooleanExtra(EXTRA_GATE_CHECKED, false) == true) {
                    // 门禁已判过，直接常驻，不再触发备份（triggerBackup=false 的场景）
                } else {
                    NetworkGate.onNetworkChanged(this, "服务启动", triggerBackup = false)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        alive = false
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        runCatching { contentResolver.unregisterContentObserver(mediaObserver) }
        photoDebounce = null
        mainHandler.removeCallbacksAndMessages(null)
        // 暂停中的执行线程阻塞在闸门上：服务被停止（关开关 / 网络断开 / 空闲自停）时
        // 必须唤醒它并中止，否则会留下一个永远不结束的后台线程与「进行中」记录。
        if (runCtl.abortPaused()) {
            logs.log("后台服务已停止：暂停中的备份将中止")
        }
        runCtl.clearQueued()
        scope.cancel()
        logs.log("后台服务已停止")
        super.onDestroy()
    }

    /** 通知栏 / 首页「暂停」：暂停当前正在执行的任务（任意来源发起，包括 6 小时兜底任务）。 */
    private fun pauseRun() {
        val live = runCtl.live.value
        if (live == null) {
            logs.log("当前没有正在执行的备份，忽略暂停请求")
            scheduleIdleIfNotRunning("暂停请求")
            return
        }
        if (runCtl.pause()) {
            logs.log("已暂停备份「${live.profileName}」")
        }
        synchronized(notificationLock) {
            if (runCtl.isPaused) {
                updateNotification("已暂停", currentRunText(), pauseToggle = true)
            }
        }
    }

    /** 通知栏 / 首页「继续」：从暂停处恢复。 */
    private fun resumeRun() {
        val live = runCtl.live.value
        if (live == null) {
            logs.log("当前没有正在执行的备份，忽略继续请求")
            scheduleIdleIfNotRunning("继续请求")
            return
        }
        if (runCtl.resume()) {
            logs.log("继续备份「${live.profileName}」")
        }
        synchronized(notificationLock) {
            if (!runCtl.isPaused) {
                updateNotification("备份中…", currentRunText(), pauseToggle = false)
            }
        }
        // 本轮若不是本服务发起的（如 6 小时定时任务），恢复后不再需要前台常驻，按门禁自停
        scheduleIdleIfNotRunning("暂停控制结束")
    }

    /**
     * 通知栏 / 顶部按钮「停止」：结束当前这一轮（无论运行还是暂停），
     * 已上传的保留，未传的留待下次；排队中的请求一并清空。
     * 与「暂停」不同：暂停可以原地继续当前文件，停止不保留当前文件的上传进度（临时文件清理）。
     */
    private fun stopRun() {
        val live = runCtl.live.value
        if (live == null) {
            logs.log("当前没有正在执行的备份，忽略停止请求")
            scheduleIdleIfNotRunning("停止请求")
            return
        }
        if (runCtl.stop()) {
            logs.log("正在停止备份「${live.profileName}」：已上传的保留，未传的留待下次")
        }
        if (!pending.isEmpty) {
            pending.clear()
            runCtl.clearQueued()
            logs.log("已清除排队中的备份请求")
        }
        synchronized(notificationLock) {
            updateNotification("正在停止…", currentRunText(), pauseToggle = null)
        }
    }

    private fun scheduleIdleIfNotRunning(trigger: String) {
        if (running) return
        mainHandler.postDelayed({
            if (!running) {
                // 本轮由定时任务等非服务入口发起时，服务只是被临时拉起来提供暂停/继续
                // 通知与按钮；控制结束就停掉，避免留下一个无事可做的常驻前台服务。
                logs.log("$trigger：停止临时拉起的前台服务")
                BackupService.stop(this@BackupService)
            }
        }, IDLE_CHECK_DELAY_MS)
    }

    private fun currentRunText(): String =
        runCtl.live.value?.text()?.takeIf { it.isNotBlank() }
            ?: lastProgressText.ifBlank { "正在检查新文件" }

    /**
     * @param manual 本次是否为手动执行。手动时忽略每份任务配置的 Wi-Fi / 充电条件；
     *   自动事件（网络、相册、打开 App、定时任务、网络恢复等）仍受条件约束。
     */
    private fun maybeRun(
        trigger: String,
        force: Boolean = false,
        profileIds: List<String> = emptyList(),
        forceAll: Boolean = false,
        manual: Boolean = false,
    ) {
        if (running) {
            // 自动事件（网络/相册变化）由调用方节流后丢弃即可；但用户或「打开 App」
            // 明确点名的请求不能丢，否则表现为"点了执行没反应"。
            if (force && profileIds.isEmpty()) {
                // 没有点名任务（整轮备份）时无处排队：本轮已经在跑的批次已覆盖全部
                // 自动任务，再来一轮纯属重复。
                logs.log("已有任务在运行，忽略一次整轮请求（$trigger）")
            } else if (force) {
                val queued = pending.offer(trigger, profileIds, forceAll, manual)
                // 排队结果要让界面看得见，否则用户以为点击没生效
                runCtl.setQueued(pending.pendingIds)
                logs.log(
                    if (queued) {
                        "已有任务在运行，${profileIds.size} 个请求已排队（$trigger）"
                    } else {
                        "请求已在队列中，忽略重复（$trigger）"
                    }
                )
            }
            return
        }

        // 用户主动点执行时重置续传计数；「继续上传」是内部续传，不重置
        if (force && trigger != TriggerPolicy.TRIGGER_CONTINUE) chainRounds = 0

        val now = System.currentTimeMillis()
        val elapsed = now - lastTriggerAt
        if (!force && elapsed < DEBOUNCE_MS) {
            // 关键事件（比如刚连上 Wi-Fi）可能正好落在上一次性事件的节流窗口内，
            // 直接丢弃会导致"回家了但没自动备份"。这里安排一次补跑。
            if (!debounceScheduled) {
                debounceScheduled = true
                mainHandler.postDelayed({
                    debounceScheduled = false
                    maybeRun("延迟补跑")
                }, DEBOUNCE_MS - elapsed + 500)
            }
            return
        }
        lastTriggerAt = now
        launch(trigger, profileIds, forceAll, manual)
    }

    /**
     * 起一批任务。[profileIds] 为空表示跑所有开启「自动备份」的任务。
     * 批次内串行执行，整批共用一次 `running` 窗口。
     */
    private fun launch(trigger: String, profileIds: List<String>, forceAll: Boolean, manual: Boolean) {
        running = true
        // 新批次开始：清掉上一批可能残留的手动停止标记，否则这一批第一份任务就会被跳过
        runCtl.clearStopLatch()
        scope.launch {
            try {
                synchronized(notificationLock) {
                    lastProgressText = "正在检查新文件"
                    updateNotification("备份中…", lastProgressText, pauseToggle = false)
                }
                if (profileIds.isEmpty()) {
                    runAll(trigger, manual)
                } else {
                    var executed = 0
                    for (id in profileIds) {
                        // 手动停止后不再启动剩余任务（批次级停止标记跨任务保持）
                        if (runCtl.isStopLatched) break
                        val outcome = runSingle(id, trigger, forceAll, manual)
                        if (outcome != null) executed++
                        if (outcome?.aborted == true || runCtl.isStopLatched) break
                    }
                    if (runCtl.isStopLatched && executed < profileIds.size) {
                        val left = profileIds.size - executed
                        logs.log("手动停止：其余 $left 个任务未执行")
                        updateNotification("已停止", "${runCtl.stopMessage()}（已执行 $executed 个任务）")
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                // 协程里未捕获的 Error（如 NoClassDefFoundError）会直接杀掉进程，
                // 表现为"闪退"，所以这里必须捕获 Throwable 而不是 Exception。
                logs.log("备份线程异常：${t.javaClass.name}")
                runCatching { updateNotification("备份异常", t.javaClass.simpleName) }
            } finally {
                running = false
                val hasPending = drainPending()
                // 一批跑完且没有排队：如果此时开关已关或网络已断开，服务就不该继续占后台。
                // 延迟几秒再判，给用户留一点看通知结果的时间。
                if (!hasPending) {
                    mainHandler.postDelayed({
                        if (!running) NetworkGate.evaluateIdle(this@BackupService, "批次结束")
                    }, IDLE_CHECK_DELAY_MS)
                }
            }
        }
    }

    /** 跑完一批后执行排队中的请求；返回 true 表示还有批次在跑。 */
    private fun drainPending(): Boolean {
        val batch = pending.drain() ?: return false
        runCtl.clearQueued()
        logs.log("执行排队中的 ${batch.profileIds.size} 个任务（${batch.trigger}）")
        lastTriggerAt = System.currentTimeMillis()
        chainRounds = 0
        launch(batch.trigger, batch.profileIds, batch.forceAll, batch.manual)
        return true
    }

    private suspend fun runSingle(
        profileId: String,
        trigger: String,
        forceAll: Boolean,
        manual: Boolean,
    ): BackupEngine.Outcome? {
        val profile = try {
            ProfileStore(this).find(profileId)
        } catch (t: Throwable) {
            logs.log("读取任务配置失败：${t.javaClass.simpleName} ${t.message}")
            updateNotification("任务配置损坏", "已保留原文件与 .corrupt 副本，未覆盖写入")
            return null
        }
        if (profile == null) {
            logs.log("任务不存在：$profileId")
            updateNotification("任务不存在", "配置可能已被删除")
            return null
        }
        val connection = ConfigStore(this).loadConnection()
        val outcome = BackupEngine.runProfile(
            context = this,
            profile = profile,
            connection = connection,
            trigger = trigger,
            forceAll = forceAll,
            checkTriggerConditions = TriggerPolicy.shouldCheckConditions(manual),
        ) { progress ->
            notifyProgress(progress.text())
        }
        updateNotification(if (outcome.aborted) "已停止" else statusTitle(outcome.status), outcome.message)
        continueIfNeeded(outcome, profileId, forceAll, manual)
        return outcome
    }

    /**
     * 单次上限没传完时继续跑下一批。
     *
     * 没有这段的话，`单次上限` 设成 3 就真的只能靠下一次网络事件推动，
     * 用户会觉得"点了执行却只传了 3 张就停了"。只有本轮确有进展才续传，
     * 连续空转（全部失败）时立即停下，避免死循环。
     *
     * 续传继承本轮的 [manual]，避免手动执行到一半被 Wi-Fi / 充电条件打断。
     */
    private fun continueIfNeeded(
        outcome: BackupEngine.Outcome,
        profileId: String?,
        forceAll: Boolean,
        manual: Boolean,
    ) {
        val progressed = outcome.uploaded > 0 || outcome.skipped > 0
        if (!outcome.aborted && !runCtl.isStopLatched && outcome.deferred == 0 &&
            outcome.remaining > 0 && progressed && chainRounds < MAX_CHAIN_ROUNDS
        ) {
            chainRounds++
            logs.log("还剩 ${outcome.remaining} 项，2 秒后继续（第 $chainRounds 轮）")
            mainHandler.postDelayed({
                maybeRun(
                    TriggerPolicy.TRIGGER_CONTINUE,
                    force = true,
                    profileIds = listOfNotNull(profileId),
                    forceAll = forceAll,
                    manual = manual,
                )

            }, 2_000L)
        } else {
            chainRounds = 0
        }
    }

    private suspend fun runAll(trigger: String, manual: Boolean) {
        val outcomes = BackupEngine.runAuto(
            this,
            trigger,
            checkTriggerConditions = TriggerPolicy.shouldCheckConditions(manual),
        ) { progress ->
            notifyProgress(progress.text())
        }
        if (outcomes.isEmpty()) {
            updateNotification("自动备份待命", "没有开启自动备份的任务")
            return
        }
        val uploaded = outcomes.sumOf { it.uploaded }
        val failed = outcomes.sumOf { it.failed }
        val skippedFiles = outcomes.sumOf { it.skipped }
        val skippedTasks = outcomes.count { it.status == BackupStatus.SKIPPED }
        val remaining = outcomes.sumOf { it.remaining }
        val progressed = uploaded + outcomes.sumOf { it.skipped } > 0
        val aborted = outcomes.any { it.aborted } || runCtl.isStopLatched
        val deferred = outcomes.sumOf { it.deferred }
        val text = if (aborted) {
            // 已停止时剩余任务不会再跑，直接说明执行到哪，避免看起来像「跑完了」
            "已中止本轮（已执行 ${outcomes.size} 个任务）"
        } else buildString {
            append("${outcomes.size} 个任务")
            if (uploaded > 0) append("，上传 $uploaded 项")
            if (failed > 0) append("，失败 $failed 项")
            if (skippedFiles > 0) append("，跳过 $skippedFiles 项")
            if (skippedTasks > 0) append("，$skippedTasks 个未执行")
        }
        updateNotification(
            if (aborted) "已停止" else if (failed > 0) "备份部分失败" else "备份完成",
            text
        )
        if (!aborted && deferred == 0 && remaining > 0 && progressed && chainRounds < MAX_CHAIN_ROUNDS) {
            chainRounds++
            logs.log("还剩 $remaining 项，2 秒后继续（第 $chainRounds 轮）")
            mainHandler.postDelayed({
                maybeRun(TriggerPolicy.TRIGGER_CONTINUE, force = true, manual = manual)
            }, 2_000L)
        } else {
            chainRounds = 0
        }
    }

    private fun statusTitle(status: BackupStatus): String = when (status) {
        BackupStatus.SUCCESS -> "备份完成"
        BackupStatus.PARTIAL -> "备份部分失败"
        BackupStatus.FAILED -> "备份失败"
        BackupStatus.SKIPPED -> "已跳过"
        BackupStatus.RUNNING -> "备份中…"
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, text: String, pauseToggle: Boolean? = null): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (pauseToggle != null) {
            // 正在备份 → 显示「暂停」；已暂停 → 显示「继续」。两个 action 互斥，
            // 避免通知栏同时出现两个相反按钮。
            val action = if (pauseToggle) ACTION_RESUME else ACTION_PAUSE
            val label = if (pauseToggle) "继续" else "暂停"
            val icon = if (pauseToggle) R.drawable.ic_play else R.drawable.ic_pause
            val requestCode = if (pauseToggle) REQ_RESUME else REQ_PAUSE
            val toggleIntent = Intent(this, BackupService::class.java).setAction(action)
            val togglePending = PendingIntent.getService(
                this,
                requestCode,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(icon, label, togglePending)

            // 「停止」与暂停/继续并列：结束本轮，不保留当前文件的上传进度
            val stopIntent = Intent(this, BackupService::class.java).setAction(ACTION_STOP)
            val stopPending = PendingIntent.getService(
                this,
                REQ_STOP,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_stop, "停止", stopPending)
        }
        return builder.build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    /**
     * 上传进度回调很密（150ms 一次），通知栏按 1 秒节流。
     * 系统本身也会限流连续 `notify`，更重要的是没必要每次都重建通知。
     */
    private fun notifyProgress(text: String) {
        synchronized(notificationLock) {
            lastProgressText = text
            val now = SystemClock.elapsedRealtime()
            if (now - lastProgressNotifyAt < 1_000L) return
            lastProgressNotifyAt = now
            val paused = runCtl.isPaused
            updateNotification(if (paused) "已暂停" else "备份中…", text, pauseToggle = paused)
        }
    }

    private fun updateNotification(title: String, text: String, pauseToggle: Boolean? = null) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIF_ID, buildNotification(title, text, pauseToggle))
    }

    companion object {
        /**
         * 上次成功进入前台的时刻（elapsedRealtime）。停止时用它判定是否落在
         * 系统 FGS 启动超时窗口内——窗口内 stopService 会造成"启动即停"闪退。
         */
        @Volatile
        private var foregroundReadyAt = 0L

        /** 当前进程内服务是否已创建并成功进入前台；[RestoreWorker] 用它避免重复拉起。 */
        @Volatile
        private var alive = false

        fun isAlive(): Boolean = alive

        private val stopHandler = Handler(Looper.getMainLooper())
        private var pendingStop: Runnable? = null

        /** 服务被重新拉起时撤销待执行的停止，避免刚起来又被旧任务停掉。 */
        fun cancelPendingStop() {
            pendingStop?.let { stopHandler.removeCallbacks(it) }
            pendingStop = null
        }

        /**
         * 统一停止入口：若仍在 FGS 启动保护窗口内，延迟到窗口结束再停。
         * 所有门禁 / 空闲 / 用户关闭都走这里，不再直接 stopService。
         */
        fun stop(context: Context) {
            val delay = FgsStopGuard.remainingDelayMs(foregroundReadyAt, SystemClock.elapsedRealtime())
            if (delay <= 0L) {
                cancelPendingStop()
                stopNow(context)
                return
            }
            if (pendingStop != null) return // 抖动期间不重复排队
            val app = context.applicationContext
            val task = object : Runnable {
                override fun run() {
                    pendingStop = null
                    // 到点后重新判定：期间若服务又被重新拉起并进了前台，再顺延一次。
                    val again = FgsStopGuard.remainingDelayMs(
                        foregroundReadyAt, SystemClock.elapsedRealtime()
                    )
                    if (again > 0L) stop(app) else stopNow(app)
                }
            }
            pendingStop = task
            stopHandler.postDelayed(task, delay)
            app.appContainer.logs.log("前台服务启动保护：${delay}ms 后停止后台服务")
        }

        private fun stopNow(context: Context) {
            context.stopService(Intent(context, BackupService::class.java))
        }

        const val ACTION_RUN_ALL = "com.dsh.photobak.action.RUN_ALL"
        const val ACTION_RUN_PROFILE = "com.dsh.photobak.action.RUN_PROFILE"
        const val ACTION_RUN_BATCH = "com.dsh.photobak.action.RUN_BATCH"
        /** 网络恢复后由 NetworkGate 拉起，跑一轮自动备份。 */
        const val ACTION_NETWORK_RESTORE = "com.dsh.photobak.action.NETWORK_RESTORE"
        /** 手动暂停 / 继续 / 停止（首页按钮与通知栏 action 共用）。 */
        const val ACTION_PAUSE = "com.dsh.photobak.action.PAUSE"
        const val ACTION_RESUME = "com.dsh.photobak.action.RESUME"
        const val ACTION_STOP = "com.dsh.photobak.action.STOP"
        const val EXTRA_PROFILE_ID = "profile_id"
        const val EXTRA_PROFILE_IDS = "profile_ids"
        const val EXTRA_TRIGGER = "trigger"
        /** 内部标记：本次启动已经过 NetworkGate 判定，onStartCommand 不要重复判门禁。 */
        const val EXTRA_GATE_CHECKED = "gate_checked"
        /** 「上传全部文件」：忽略增量索引。 */
        const val EXTRA_FULL = "full_scan"

        /** 历史记录里展示的触发来源，别写成"手动"——用户会以为是自己去点的。 */
        const val TRIGGER_ON_APP_OPEN = "打开 App"

        /** 首页「一键执行」按钮：显式跑所有已开启的任务（手动，不看触发条件）。 */
        const val TRIGGER_RUN_ALL = TriggerPolicy.TRIGGER_RUN_ALL

        /** 刚在任务编辑页勾上「打开 App 时自动执行」时立即跑的那一次。 */
        const val TRIGGER_ON_ENABLE = "开启自动执行"

        private const val CHANNEL_ID = "backup_service"
        private const val NOTIF_ID = 1001
        private const val REQ_PAUSE = 2
        private const val REQ_RESUME = 3
        private const val REQ_STOP = 4
        private const val DEBOUNCE_MS = 20_000L
        /** 相册变更防抖：60 秒无新变化才自动备份（连拍/视频写入期间不会触发半成品上传）。 */
        private const val PHOTO_DEBOUNCE_MS = 60_000L

        /** 续传轮数上限：配合单次上限，最多 100 轮后交还给下一次网络/定时触发。 */
        private const val MAX_CHAIN_ROUNDS = 100
        private const val TRIGGER_CONTINUE = TriggerPolicy.TRIGGER_CONTINUE

        /** 服务启动后多久内收到的"网络可用"仍算现状回调，超出就是真实变化。 */
        private const val STARTUP_NETWORK_GRACE_MS = 3_000L

        /** 批次结束后延迟这么久再判「是否该自停」，留出看通知结果的时间。 */
        private const val IDLE_CHECK_DELAY_MS = 5_000L

        fun start(context: Context) {
            cancelPendingStop()
            ContextCompat.startForegroundService(
                context,
                Intent(context, BackupService::class.java)
            )
        }

        /** 执行指定的一份配置；[full] 为真时忽略增量索引重传全部文件。 */
        fun startProfile(context: Context, profileId: String, full: Boolean = false) {
            cancelPendingStop()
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
            cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).apply {
                action = ACTION_RUN_BATCH
                putStringArrayListExtra(EXTRA_PROFILE_IDS, ArrayList(profileIds))
                putExtra(EXTRA_TRIGGER, trigger)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** 门禁已判定可达后的纯保活启动，跳过 onStartCommand 的重复门禁判定。 */
        fun startAfterGateCheck(context: Context) {
            cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).apply {
                putExtra(EXTRA_GATE_CHECKED, true)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** 网络恢复：拉起服务并立刻跑一轮自动备份。 */
        fun startForNetwork(context: Context, trigger: String = "网络恢复") {
            cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).apply {
                action = ACTION_NETWORK_RESTORE
                putExtra(EXTRA_TRIGGER, trigger)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** 手动暂停当前任务（首页任务卡按钮）。 */
        fun requestPause(context: Context) {
            cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).setAction(ACTION_PAUSE)
            ContextCompat.startForegroundService(context, intent)
        }

        /** 继续被暂停的任务（首页任务卡按钮）。 */
        fun requestResume(context: Context) {
            cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).setAction(ACTION_RESUME)
            ContextCompat.startForegroundService(context, intent)
        }

        /** 停止当前这一轮（顶部按钮 / 通知栏 action）。 */
        fun requestStop(context: Context) {
            cancelPendingStop()
            val intent = Intent(context, BackupService::class.java).setAction(ACTION_STOP)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
