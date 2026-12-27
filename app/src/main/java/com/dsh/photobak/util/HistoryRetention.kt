package com.dsh.photobak.util

import com.dsh.photobak.data.BackupRecord

/**
 * 备份记录保留策略：不设条数上限，按开始时间只保留最近 [DAYS] 天。
 * 纯 JVM 逻辑，HistoryStore 读写时共用同一口径。
 */
object HistoryRetention {

    const val DAYS = 120L
    private const val DAY_MS = 24L * 60 * 60 * 1000

    fun cutoff(now: Long, days: Long = DAYS): Long = now - days * DAY_MS

    /** 按 startedAt 过滤；恰好落在边界（>= cutoff）的记录保留。 */
    fun retain(
        records: List<BackupRecord>,
        now: Long = System.currentTimeMillis(),
        days: Long = DAYS,
    ): List<BackupRecord> {
        val boundary = cutoff(now, days)
        return records.filter { it.startedAt >= boundary }
    }
}
