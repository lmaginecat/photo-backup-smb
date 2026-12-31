package com.dsh.photobak.domain.plan

/**
 * 上传前空间预检（纯计算，不碰 SMB）。
 *
 * 把「远端剩余空间」按本批文件大小逐个分配：放得下的正常上传，放不下的标记为
 * 待下次。与「按顺序遇到第一个放不下的就整批停」不同，这里会跳过超大文件继续
 * 安排后续小文件，尽量把能传的传完，避免一个 20 GB 视频堵住后面几千张照片。
 *
 * 预留空间避免把服务器磁盘写到 100% 导致 NAS 其他服务异常：
 * 取 max(10MB, 剩余空间/20) 且不超过 50MB。
 */
object SpacePlanner {

    const val MIN_RESERVE_BYTES = 10L * 1024 * 1024
    const val MAX_RESERVE_BYTES = 50L * 1024 * 1024

    data class Plan(
        /** 可以上传的文件下标（保持原顺序）。 */
        val accepted: List<Int>,
        /** 空间不足、留待下次的文件下标。 */
        val deferred: List<Int>,
        /** 本批放得下文件的总字节数。 */
        val requiredBytes: Long,
        /** 被推迟文件的总字节数（用于文案说明缺口）。 */
        val deferredBytes: Long,
        /** 扣除预留后的可用空间。 */
        val usableBytes: Long,
    )

    fun defaultReserve(freeBytes: Long): Long {
        if (freeBytes <= 0L) return 0L
        val reserve = Math.max(MIN_RESERVE_BYTES, freeBytes / 20)
        return Math.min(MAX_RESERVE_BYTES, reserve)
    }

    fun plan(
        sizes: List<Long>,
        freeBytes: Long,
        reserveBytes: Long = defaultReserve(freeBytes),
    ): Plan {
        var remaining = (freeBytes - reserveBytes.coerceAtLeast(0L)).coerceAtLeast(0L)
        val usable = remaining
        val accepted = ArrayList<Int>(sizes.size)
        val deferred = ArrayList<Int>()
        var required = 0L
        var deferredBytes = 0L

        sizes.forEachIndexed { index, rawSize ->
            val size = rawSize.coerceAtLeast(0L)
            if (size == 0L || size <= remaining) {
                accepted += index
                required += size
                remaining -= size
            } else {
                deferred += index
                deferredBytes += size
            }
        }
        return Plan(accepted, deferred, required, deferredBytes, usable)
    }
}
