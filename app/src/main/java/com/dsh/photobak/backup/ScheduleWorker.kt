package com.dsh.photobak.backup

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.appContainer
import com.dsh.photobak.backupEngine
import com.dsh.photobak.domain.schedule.ScheduleWindow
import kotlinx.coroutines.CancellationException
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit

/**
 * 自定义定时窗口调度器：按开启「定时窗口」且开启自动备份的任务，
 * 计算下一次窗口开始时间并投递一次性 Work；执行后再排下一次。
 *
 * 真正的窗口判断、Wi-Fi/充电判断仍在 [BackupEngine.checkConditions] 里做，
 * 这里只负责在窗口开始附近把任务叫醒（Work 延迟可能受系统省电策略影响）。
 */
class ScheduleWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!ConfigStore(applicationContext).serviceEnabled) {
            ensureScheduled(applicationContext)
            return Result.success()
        }
        return try {
            // 只跑启用了定时窗口的任务；窗口内条件不满足时引擎会跳过并记入历史
            applicationContext.backupEngine.runAuto(
                applicationContext,
                TRIGGER_SCHEDULE,
                checkTriggerConditions = true,
                profileFilter = { it.scheduleEnabled },
            )
            ensureScheduled(applicationContext)
            Result.success()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            applicationContext.appContainer.logs.log("定时窗口任务异常：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
            ensureScheduled(applicationContext)
            Result.retry()
        }
    }

    companion object {
        const val TRIGGER_SCHEDULE = "定时窗口"
        private const val WORK_NAME = "schedule-window"

        /**
         * 重新计算下一次窗口开始时间并替换已排队的 Work。
         * 服务关闭或没有启用定时窗口的任务时取消排队。
         * 在 App 启动、任务保存/删除、自动开关变化后调用。
         */
        fun ensureScheduled(context: Context) {
            val app = context.applicationContext
            val workManager = WorkManager.getInstance(app)
            if (!ConfigStore(app).serviceEnabled) {
                workManager.cancelUniqueWork(WORK_NAME)
                return
            }
            val profiles = runCatching { ProfileStore(app).list() }.getOrNull().orEmpty()
            val now = LocalDateTime.now()
            var earliest: LocalDateTime? = null
            for (profile in profiles) {
                if (!profile.autoEnabled || !profile.scheduleEnabled) continue
                val next = ScheduleWindow.nextStart(
                    now, ScheduleWindow.parseDays(profile.scheduleDays), profile.scheduleStartMinute
                ) ?: continue
                if (earliest == null || next.isBefore(earliest)) earliest = next
            }
            if (earliest == null) {
                workManager.cancelUniqueWork(WORK_NAME)
                return
            }
            val delayMs = Duration.between(now, earliest).toMillis().coerceAtLeast(1_000L)
            val request = OneTimeWorkRequestBuilder<ScheduleWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
