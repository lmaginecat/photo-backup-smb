package com.dsh.photobak.util

import java.net.InetSocketAddress
import java.net.Socket

/**
 * SMB 主机可达性判定：决定「后台服务是否应该存活」。
 *
 * 用户口径：没连到备份服务器所在网络时，App 不留在后台；连上后自动恢复。
 * 判定用 TCP 连 [DEFAULT_PORT]（SMB 端口）而不是 ping 网关——网关通但服务器不在
 * 同一网段时仍然备份不了，只有真正连得上服务器才算「对应的网络」。
 *
 * 纯 JVM 对象，[decide] 与 [ReachabilityGate] 都可单测，不依赖 Android 环境。
 */
object SmbReachability {
    const val DEFAULT_PORT = 445
    const val DEFAULT_TIMEOUT_MS = 1_500

    enum class Decision { START, KEEP_OFF }

    /** 核心状态机：只有「用户开了服务」且「服务器可达」才让后台存活。 */
    fun decide(serviceEnabled: Boolean, reachable: Boolean): Decision =
        if (serviceEnabled && reachable) Decision.START else Decision.KEEP_OFF

    /**
     * 真正连一次服务器的 SMB 端口。必须在 IO 线程调用（connect 会阻塞）。
     * host 为空、端口非法、任何异常一律按「不可达」处理——探测失败不能让服务崩。
     */
    fun probe(
        host: String,
        port: Int = DEFAULT_PORT,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): Boolean {
        if (host.isBlank() || port !in 1..65535 || timeoutMs <= 0) return false
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host.trim(), port), timeoutMs)
            true
        } catch (t: Throwable) {
            false
        } finally {
            runCatching { socket.close() }
        }
    }
}

/**
 * 探测结果缓存：网络回调（含信号强度变化）会高频触发，每次都真连一次
 * 445 端口既费电又会拖慢主线程路径。同一 host 在 [ttlMs] 内复用上次结果。
 *
 * 纯 JVM 实现，时间由调用方传入，单测可直接验证过期/换 host 行为。
 */
class ReachabilityGate(private val ttlMs: Long = 30_000L) {
    private var cachedHost: String? = null
    private var cachedAt: Long = Long.MIN_VALUE
    private var cachedValue: Boolean = false

    fun isReachable(host: String, now: Long, probe: (String) -> Boolean): Boolean {
        if (host.isBlank()) return false
        if (host == cachedHost && now - cachedAt in 0 until ttlMs) return cachedValue
        val value = probe(host)
        cachedHost = host
        cachedAt = now
        cachedValue = value
        return value
    }

    /** 换网络 / 用户改了服务器地址时主动清缓存，避免沿用旧判定。 */
    fun invalidate() {
        cachedHost = null
        cachedAt = Long.MIN_VALUE
        cachedValue = false
    }
}
