package com.dsh.photobak.core.state

/**
 * v2 单次备份执行的实时状态（唯一事实源）。
 *
 * 迁移自 v1 的 `backup.LiveRun`：纯数据 + 纯计算，不依赖 Android。
 * 与 v1 的差异：不再内嵌展示文案（`text()`），文案由 UI 层按本快照拼装；
 * 时间一律由调用方传入或由 [RunStateStore] 注入的时钟提供，便于单测。
 */
data class RunState(
    val profileId: String,
    val profileName: String,
    val phase: Phase,
    /** 当前是本轮第几项（1 起）。 */
    val index: Int = 0,
    /** 本轮待处理项数。 */
    val total: Int = 0,
    val fileName: String = "",
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    /** 当前这个文件开始传输的时刻，用来算速率。 */
    val fileStartedAt: Long = 0L,
    /** 用户手动暂停中：进度保持不变，等待「继续」。 */
    val paused: Boolean = false,
    /** 当前是小文件并行上传：index 表示已完成文件数+1，bytes 表示本波合计进度。 */
    val concurrent: Boolean = false,
) {
    enum class Phase { SCAN, CHECK, UPLOAD, DEDUP }

    val filePercent: Int
        get() = if (bytesTotal <= 0L) 0 else (bytesDone * 100 / bytesTotal).toInt().coerceIn(0, 100)

    /** 有确定的百分比可画，否则进度条走不确定态。 */
    val hasPercent: Boolean
        get() = phase == Phase.UPLOAD && total > 0

    /**
     * 总体进度 0~100：已完成项数 + 当前文件已传的字节比例。
     * 单个大文件占满一整格时，进度条也不会一直卡在 0。
     */
    val percent: Int
        get() {
            if (total <= 0) return 0
            val finished = (index - 1).coerceAtLeast(0).toDouble()
            val part = if (bytesTotal > 0L) {
                (bytesDone.toDouble() / bytesTotal).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            return (((finished + part) * 100) / total).toInt().coerceIn(0, 100)
        }

    /** 瞬时速率（字节/秒）。样本太短（<0.8 秒）时不给数字，避免出现离谱的值。 */
    fun bytesPerSecond(now: Long): Long {
        val elapsed = now - fileStartedAt
        if (elapsed < MIN_RATE_WINDOW_MS || bytesDone <= 0L) return 0L
        return bytesDone * 1000L / elapsed
    }

    companion object {
        const val MIN_RATE_WINDOW_MS = 800L
    }
}
