package com.dsh.photobak.backup

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.appContainer
import com.dsh.photobak.backupEngine
import kotlinx.coroutines.CancellationException

/**
 * 周期兜底任务：每 6 小时在非计费网络下尝试一次。
 * 前台服务被 ROM 杀掉时，这条链路还能保证最终会备份。
 *
 * 只有用户显式打开「启用后台自动备份」才会真正执行，否则直接跳过，
 * 避免用户关掉开关后后台仍在偷偷跑（也避免配置为空时反复失败）。
 */
class BackupWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!ConfigStore(applicationContext).serviceEnabled) {
            return Result.success()
        }

        return try {
            applicationContext.backupEngine.runAuto(applicationContext, "定时任务")
            Result.success()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            applicationContext.appContainer.logs.log("定时任务异常：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
            Result.retry()
        }
    }
}
