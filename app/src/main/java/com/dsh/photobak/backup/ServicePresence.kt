package com.dsh.photobak.backup

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.dsh.photobak.appContainer
import com.dsh.photobak.util.FgsStopGuard

/**
 * 备份服务在进程内的存在状态（替代 v1 `BackupService` companion 里的 `@Volatile` 静态字段）。
 *
 * 由 [com.dsh.photobak.App] 持有（`Context.servicePresence`），记录：
 * - [alive]：服务是否已创建并成功进入前台（[RestoreWorker] 用它避免重复拉起）；
 * - [foregroundReadyAt]：上次成功进入前台的时刻（elapsedRealtime）。停止时用它判定是否落在
 *   系统 FGS 启动超时窗口内——窗口内 stopService 会造成"启动即停"闪退；
 * - FGS 保护窗口内的延迟停止（[stop] / [cancelPendingStop]）。
 */
class ServicePresence {

    @Volatile
    var alive: Boolean = false

    @Volatile
    var foregroundReadyAt: Long = 0L
        private set

    private val stopHandler = Handler(Looper.getMainLooper())
    private var pendingStop: Runnable? = null

    /** 服务真正进入前台时调用：记录时刻，供 [FgsStopGuard] 判定停止时机。 */
    fun markForegroundReady() {
        foregroundReadyAt = SystemClock.elapsedRealtime()
    }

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
}
