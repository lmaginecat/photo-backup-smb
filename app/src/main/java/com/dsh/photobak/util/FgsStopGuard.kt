package com.dsh.photobak.util

import kotlin.math.max

/**
 * 前台服务「启动即停」保护。
 *
 * 背景：Android 要求 `startForegroundService()` 之后必须在约 5 秒内调用
 * `startForeground()`，否则抛 `ForegroundServiceDidNotStartInTimeException`
 * 直接杀进程。原本门禁判定「服务器不可达」时会在 `onStartCommand` 里异步
 * `stopService()`——如果这次 stop 落在启动后的几秒内，服务还没来得及把
 * 前台通知真正立起来，就被自己停掉，系统判定 FGS 启动超时，表现为随机闪退。
 * 真机上 2 秒内出现 3 个 ServiceRecord 反复 start-stop 就是这个竞态。
 *
 * 解决：服务进入前台后的 [SAFE_WINDOW_MS] 内，禁止主动 stopService；
 * 门禁要停就延迟到窗口之后再停。窗口略微大于系统 5 秒上限，留出调度余量。
 *
 * 纯 JVM 对象，时间由调用方传入（elapsedRealtime），便于单测。
 */
object FgsStopGuard {
    /** 系统 FGS 启动超时约 5 秒，留 1 秒余量。 */
    const val SAFE_WINDOW_MS = 6_000L

    /**
     * 距离可以安全停止还需等待多久。
     *
     * [foregroundAt] 为服务真正进入前台的时刻（elapsedRealtime）；
     * [now] 为当前时刻。返回 >0 表示需要延迟的毫秒数，0 表示可立即停止。
     * 时间倒流（now < foregroundAt）按刚进入前台处理，返回整个窗口，保证安全。
     */
    fun remainingDelayMs(foregroundAt: Long, now: Long, windowMs: Long = SAFE_WINDOW_MS): Long {
        if (foregroundAt <= 0L || windowMs <= 0L) return 0L
        val elapsed = max(0L, now - foregroundAt)
        return max(0L, windowMs - elapsed)
    }
}
