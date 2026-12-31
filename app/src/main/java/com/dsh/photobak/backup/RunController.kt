package com.dsh.photobak.backup

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.dsh.photobak.appContainer

/**
 * 手动控制（暂停 / 继续 / 停止）与"空闲时停掉临时服务"的收尾逻辑。
 *
 * 自 [BackupService] 拆出（行为、日志与通知文案逐条不变）：网络回调/通知栏 action
 * 最终都落到这里，再由 Service 转发调用。
 */
internal class RunController(
    private val context: Context,
    private val batches: BatchController,
    private val notifier: BackupNotifier,
) {
    private val runCtl get() = context.appContainer.run
    private val logs get() = context.appContainer.logs
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 服务销毁时清掉延迟的空闲自停检查。 */
    fun cancelScheduled() {
        mainHandler.removeCallbacksAndMessages(null)
    }

    /** 通知栏 / 首页「暂停」：暂停当前正在执行的任务（任意来源发起，包括 6 小时兜底任务）。 */
    fun pause() {
        val live = runCtl.live.value
        if (live == null) {
            logs.log("当前没有正在执行的备份，忽略暂停请求")
            scheduleIdleIfNotRunning("暂停请求")
            return
        }
        if (runCtl.pause()) {
            logs.log("已暂停备份「${live.profileName}」")
        }
        synchronized(notifier.lock) {
            if (runCtl.isPaused) {
                notifier.updateNotification("已暂停", notifier.currentRunText(), pauseToggle = true)
            }
        }
    }

    /** 通知栏 / 首页「继续」：从暂停处恢复。 */
    fun resume() {
        val live = runCtl.live.value
        if (live == null) {
            logs.log("当前没有正在执行的备份，忽略继续请求")
            scheduleIdleIfNotRunning("继续请求")
            return
        }
        if (runCtl.resume()) {
            logs.log("继续备份「${live.profileName}」")
        }
        synchronized(notifier.lock) {
            if (!runCtl.isPaused) {
                notifier.updateNotification("备份中…", notifier.currentRunText(), pauseToggle = false)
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
    fun stop() {
        val live = runCtl.live.value
        if (live == null) {
            logs.log("当前没有正在执行的备份，忽略停止请求")
            scheduleIdleIfNotRunning("停止请求")
            return
        }
        if (runCtl.stop()) {
            logs.log("正在停止备份「${live.profileName}」：已上传的保留，未传的留待下次")
        }
        if (batches.clearPending()) {
            runCtl.clearQueued()
            logs.log("已清除排队中的备份请求")
        }
        synchronized(notifier.lock) {
            notifier.updateNotification("正在停止…", notifier.currentRunText(), pauseToggle = null)
        }
    }

    private fun scheduleIdleIfNotRunning(trigger: String) {
        if (batches.running) return
        mainHandler.postDelayed({
            if (!batches.running) {
                // 本轮由定时任务等非服务入口发起时，服务只是被临时拉起来提供暂停/继续
                // 通知与按钮；控制结束就停掉，避免留下一个无事可做的常驻前台服务。
                logs.log("$trigger：停止临时拉起的前台服务")
                BackupService.stop(context)
            }
        }, BatchController.IDLE_CHECK_DELAY_MS)
    }
}
