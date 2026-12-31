package com.dsh.photobak

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.dsh.photobak.backup.BackupWorker
import com.dsh.photobak.backup.NetworkGate
import com.dsh.photobak.backup.RestoreWorker
import com.dsh.photobak.backup.ScheduleWorker
import com.dsh.photobak.core.AppContainer
import com.dsh.photobak.data.AtomicFiles
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class App : Application() {

    /** v2 依赖容器；v1 组件仍走原路径，随 P3/P4 迁移逐步接入。 */
    val container: AppContainer by lazy {
        AppContainer(logSink = { Log.i("PhotoBak", it) })
    }

    /**
     * 前台会话编号：整个 App 从后台回到前台时 +1。
     *
     * 「打开 App 时自动执行」必须是"每次真的打开"都跑，而不是每个 Activity 实例跑一次
     * （早期用 Activity 内的布尔量，进程里 resume 过一次之后就永久失效——新开启的任务
     * 从此再也不会自动执行，用户看到的就是"开了开关没反应"）。
     * 同时也不能用 onStart 直接触发：旋转屏幕、从编辑页返回都会走 onStart。
     */
    @Volatile
    var foregroundSession = 0
        private set

    private var startedActivities = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        installCrashHandler()
        configureJcifs()
        trackForeground()
        runCatching { schedulePeriodicWork() }
            .onFailure { container.logs.log("周期任务注册失败：${it.javaClass.simpleName} ${it.message}") }
        runCatching { scheduleRestoreWork() }
            .onFailure { container.logs.log("网络恢复任务注册失败：${it.javaClass.simpleName} ${it.message}") }
        // 自定义定时窗口：按各任务配置排下一次窗口开始的 Work
        runCatching { ScheduleWorker.ensureScheduled(this) }
            .onFailure { container.logs.log("定时窗口注册失败：${it.javaClass.simpleName} ${it.message}") }
        // 进程存活期间由 NetworkCallback 即时感知网络断开/恢复；进程被杀后靠 RestoreWorker 兜底
        runCatching { NetworkGate.installAppWatcher(this) }
            .onFailure { container.logs.log("网络监听安装失败：${it.javaClass.simpleName} ${it.message}") }
    }

    /**
     * 只有一个 Activity 处于 started 状态时才可能"在前台"。
     * 退到后台后延迟 700ms 再确认：旋转屏幕、系统权限弹窗都会让计数短暂归零，
     * 立刻 +1 会把旋转当成一次"重新打开"。
     */
    private fun trackForeground() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivities++
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) {
                    mainHandler.postDelayed({
                        if (startedActivities == 0) foregroundSession++
                    }, FOREGROUND_SETTLE_MS)
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /**
     * 全局崩溃记录。闪退时把堆栈落到两个可读位置：
     * - 应用私有目录 filesDir/crash.log（下次启动读出来显示在日志区）
     * - 外部私有目录 Android/data/<包名>/files/crash.log（插 USB 即可拷出，不依赖应用能启动）
     *
     * 只记录、不吞异常，仍交给系统原处理器，保证行为与原生一致。
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { persistCrash(thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun persistCrash(thread: Thread, error: Throwable) {
        val stack = StringWriter().also { sw ->
            PrintWriter(sw).use { error.printStackTrace(it) }
        }.toString()

        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val header = buildString {
            append("===== CRASH $stamp =====\n")
            append("thread: ").append(thread.name).append('\n')
            append("device: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append(" / Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("package: ").append(packageName).append('\n')
        }

        crashTargets().forEach { file ->
            runCatching {
                file.parentFile?.mkdirs()
                file.appendText(header + stack + "\n")
                if (file.length() > MAX_LOG_BYTES) {
                    AtomicFiles.writeText(file, file.readText().takeLast((MAX_LOG_BYTES / 2).toInt()))
                }
            }
        }
    }

    private fun crashTargets(): List<File> = buildList {
        add(File(filesDir, CRASH_FILE))
        runCatching { getExternalFilesDir(null) }
            .getOrNull()
            ?.let { add(File(it, CRASH_FILE)) }
    }

    /**
     * jcifs-ng 的全局参数。必须在任何 jcifs 类初始化前设置，
     * 因此放在 Application.onCreate 里先执行一遍。
     */
    private fun configureJcifs() {
        System.setProperty("jcifs.smb.client.enableSMB2", "true")
        System.setProperty("jcifs.smb.client.disableSMB1", "true")
        System.setProperty("jcifs.smb.client.soTimeout", "30000")
        System.setProperty("jcifs.smb.client.responseTimeout", "30000")
        System.setProperty("jcifs.resolveOrder", "DNS")
        // 大块读写（性能）：jcifs-ng 的 SMB2 单次请求大小取
        // min(客户端缓冲, 服务端协商的 maxRead/maxWrite)。默认两端都是 64 KB，
        // 且每次写请求要等一个往返才发下一块：Wi-Fi 往返 10~20 ms 时，64 KB/次
        // 的吞吐上限只有 3~6 MB/s，千兆 Wi-Fi 也跑不满。提到 1 MiB 后同样的大文件
        // 只需 1/16 的往返次数；服务端上限更小时会自动按协商值回退，不会出错。
        val bigBuffer = "1048576"
        System.setProperty("jcifs.smb.client.snd_buf_size", bigBuffer)
        System.setProperty("jcifs.smb.client.rcv_buf_size", bigBuffer)
    }

    private fun schedulePeriodicWork() {
        val request = PeriodicWorkRequestBuilder<BackupWorker>(6, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .build()
            )
            .build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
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
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            RESTORE_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    companion object {
        const val CRASH_FILE = "crash.log"
        private const val MAX_LOG_BYTES = 128 * 1024L
        private const val PERIODIC_WORK_NAME = "periodic-backup"
        private const val RESTORE_WORK_NAME = "network-restore"
        /** 退到后台后等这么久再确认，用于过滤旋转屏幕/系统弹窗造成的瞬时归零。 */
        private const val FOREGROUND_SETTLE_MS = 700L
    }
}

/**
 * 取进程容器的简写：`ui` / platform 组件通过它拿到由 [App] 持有的注入实例
 * （运行协调器、日志、仓库等），不再直接访问进程级 `object` 单例。
 */
val Context.appContainer: AppContainer
    get() = (applicationContext as App).container
