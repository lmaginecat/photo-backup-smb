package com.dsh.photobak.backup

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.appContainer
import com.dsh.photobak.scheduler
import com.dsh.photobak.servicePresence
import com.dsh.photobak.domain.run.RestorePolicy
import kotlinx.coroutines.CancellationException

/**
 * 网络/服务恢复检查。同一个 Worker 有两种用法（由 inputData 区分）：
 *
 * 1. **周期保活**（15 分钟）：只检查「开关 + 服务器可达」，服务不在就拉起常驻，
 *    服务活着就什么都不做——**不触发备份**。避免每 15 分钟空跑一整轮自动备份、
 *    把历史记录刷爆（真机曾累计 9948 条 / 4.7MB，其中 7202 条来自这里）。
 * 2. **断开后重连**（一次性，`trigger_backup = true`）：网络真正恢复的边沿，
 *    服务器可达就拉起服务并跑一轮自动备份。
 *
 * 开关没开时两种用法都直接跳过，不产生任何备份。
 */
class RestoreWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        val config = ConfigStore(app)
        if (!config.serviceEnabled) return Result.success()

        val triggerBackup = inputData.getBoolean(KEY_TRIGGER_BACKUP, false)
        val trigger = inputData.getString(KEY_TRIGGER) ?: "网络恢复"

        return try {
            val reachable = app.scheduler.isReachable(app)
            when (
                RestorePolicy.action(
                    serviceEnabled = true,
                    reachable = reachable,
                    serviceAlive = app.servicePresence.alive,
                    triggerBackup = triggerBackup,
                )
            ) {
                RestorePolicy.Action.NONE -> Unit
                RestorePolicy.Action.STOP -> BackupService.stop(app)
                RestorePolicy.Action.START_KEEPALIVE -> {
                    BackupService.startAfterGateCheck(app)
                    app.appContainer.logs.log("后台服务保活：服务器可达，重新拉起服务")
                }
                RestorePolicy.Action.START_AND_RUN -> {
                    BackupService.startForNetwork(app, trigger)
                    app.appContainer.logs.log("网络恢复（$trigger）：服务器可达，拉起服务并执行一轮自动备份")
                }
            }
            Result.success()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            app.appContainer.logs.log("恢复检查异常：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
            Result.retry()
        }
    }

    companion object {
        /** 为 true 时表示这是一次真实的网络恢复，拉起服务后要跑一轮自动备份。 */
        const val KEY_TRIGGER_BACKUP = "trigger_backup"
        /** 历史记录里展示的触发来源（仅 [KEY_TRIGGER_BACKUP] 为 true 时使用）。 */
        const val KEY_TRIGGER = "trigger"
    }
}
