package com.dsh.photobak.domain.plan

/**
 * 传输卡死看门狗：连接还活着、socket 也没报错，但字节长时间不推进时主动中止。
 *
 * 只做「有没有进展」判定，不负责中断线程——上传循环每 128 KB 调一次 [progress]，
 * 在块之间用 [stalled] 检查；一旦判停就抛异常，由上层重试/跳到下一文件。
 * 纯 JVM，时间可注入，便于单测。
 */
class StallGuard(
    private val limitMs: Long = DEFAULT_LIMIT_MS,
    private val now: () -> Long = System::currentTimeMillis,
    startedAt: Long = now(),
) {

    init {
        require(limitMs > 0L) { "limitMs 必须大于 0" }
    }

    @Volatile
    private var lastProgressAt: Long = startedAt

    /** 记录一次真实进展（每读完/写完一块调用）。 */
    fun progress(at: Long = now()) {
        lastProgressAt = at
    }

    /** 距上次进展已超过阈值即视为停滞。 */
    fun stalled(at: Long = now()): Boolean = at - lastProgressAt >= limitMs

    /** 已停滞多久（毫秒），未停滞返回 0。 */
    fun stalledFor(at: Long = now()): Long = (at - lastProgressAt).coerceAtLeast(0L)

    /** 阈值秒数（用于错误文案，至少 1 秒）。 */
    fun limitSeconds(): Long = (limitMs / 1000L).coerceAtLeast(1L)

    companion object {
        /** 连续 60 秒没有任何字节推进即中止该文件。 */
        const val DEFAULT_LIMIT_MS = 60_000L
    }
}
