package com.dsh.photobak.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.dsh.photobak.R
import com.dsh.photobak.core.log.LogStore
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.ui.MainActivity
import com.dsh.photobak.util.text

/**
 * 备份服务的前台通知：渠道创建、通知构建、进度节流（1 秒）、暂停/继续/停止 action。
 *
 * 自 v1 `BackupService` 拆出，行为与文案逐条不变；实例由 [BackupService] 持有。
 */
internal class BackupNotifier(
    private val context: Context,
    private val run: RunCoordinator,
    private val logs: LogStore,
) {
    /**
     * 通知栏状态锁：进度回调在 IO 线程、暂停/继续在主线程，二者都会写同一条通知。
     * 不加锁时可能出现「刚点了暂停，被一条在途的进度回调覆盖回『备份中…』」。
     */
    val lock = Any()

    /** 上一次推通知栏进度的时刻，用于节流。 */
    private var lastProgressNotifyAt = 0L

    /** 最近一次进度文案：暂停/继续时通知栏要显示它，而不是退回模糊的状态文字。 */
    private var lastProgressText = ""

    /**
     * 把服务推进前台（幂等）。失败时记日志并返回 false，由调用方决定自停。
     * 成功后的时刻记录由调用方通过 [ServicePresence.markForegroundReady] 完成。
     */
    fun ensureForeground(service: Service): Boolean = try {
        createChannel()
        startForegroundCompat(
            service,
            buildNotification(
                context.getString(R.string.notif_idle_title),
                context.getString(R.string.notif_idle_text)
            )
        )
        true
    } catch (t: Throwable) {
        logs.log("前台服务启动失败：${t.javaClass.simpleName} ${t.message}")
        false
    }

    fun currentRunText(): String =
        run.live.value?.text()?.takeIf { it.isNotBlank() }
            ?: lastProgressText.ifBlank { "正在检查新文件" }

    /** 新一轮开始：重置进度文案并立刻刷成「备份中…」。调用方需持有 [lock]。 */
    fun beginBatchNotification() {
        lastProgressText = "正在检查新文件"
        updateNotification("备份中…", lastProgressText, pauseToggle = false)
    }

    /**
     * 上传进度回调很密（150ms 一次），通知栏按 1 秒节流。
     * 系统本身也会限流连续 `notify`，更重要的是没必要每次都重建通知。
     */
    fun notifyProgress(text: String) {
        synchronized(lock) {
            lastProgressText = text
            val now = SystemClock.elapsedRealtime()
            if (now - lastProgressNotifyAt < 1_000L) return
            lastProgressNotifyAt = now
            val paused = run.isPaused
            updateNotification(if (paused) "已暂停" else "备份中…", text, pauseToggle = paused)
        }
    }

    fun updateNotification(title: String, text: String, pauseToggle: Boolean? = null) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(NOTIF_ID, buildNotification(title, text, pauseToggle))
    }

    private fun createChannel() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, text: String, pauseToggle: Boolean? = null): Notification {
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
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
            val action = if (pauseToggle) BackupService.ACTION_RESUME else BackupService.ACTION_PAUSE
            val label = if (pauseToggle) "继续" else "暂停"
            val icon = if (pauseToggle) R.drawable.ic_play else R.drawable.ic_pause
            val requestCode = if (pauseToggle) REQ_RESUME else REQ_PAUSE
            val toggleIntent = Intent(context, BackupService::class.java).setAction(action)
            val togglePending = PendingIntent.getService(
                context,
                requestCode,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(icon, label, togglePending)

            // 「停止」与暂停/继续并列：结束本轮，不保留当前文件的上传进度
            val stopIntent = Intent(context, BackupService::class.java).setAction(BackupService.ACTION_STOP)
            val stopPending = PendingIntent.getService(
                context,
                REQ_STOP,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_stop, "停止", stopPending)
        }
        return builder.build()
    }

    private fun startForegroundCompat(service: Service, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            service.startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            service.startForeground(NOTIF_ID, notification)
        }
    }

    companion object {
        fun statusTitle(status: BackupStatus): String = when (status) {
            BackupStatus.SUCCESS -> "备份完成"
            BackupStatus.PARTIAL -> "备份部分失败"
            BackupStatus.FAILED -> "备份失败"
            BackupStatus.SKIPPED -> "已跳过"
            BackupStatus.RUNNING -> "备份中…"
        }

        private const val CHANNEL_ID = "backup_service"
        private const val NOTIF_ID = 1001
        private const val REQ_PAUSE = 2
        private const val REQ_RESUME = 3
        private const val REQ_STOP = 4
    }
}
