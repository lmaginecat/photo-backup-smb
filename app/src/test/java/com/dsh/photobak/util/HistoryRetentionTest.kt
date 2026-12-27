package com.dsh.photobak.util

import com.dsh.photobak.data.BackupRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryRetentionTest {

    private val now = 1_800_000_000_000L
    private val dayMs = 24L * 60 * 60 * 1000

    private fun record(id: String, startedAt: Long) = BackupRecord(
        id = id,
        profileId = "p",
        profileName = "测试任务",
        sourceLabel = "DCIM",
        targetPath = "\\\\host\\share\\dir",
        trigger = "手动",
        startedAt = startedAt,
    )

    @Test
    fun keepsExactly120DaysAndDropsOlder() {
        val boundary = HistoryRetention.cutoff(now)
        val records = listOf(
            record("on-boundary", boundary),
            record("1ms-old", boundary - 1),
            record("119-days", now - 119 * dayMs),
            record("future", now + dayMs),
        )
        assertEquals(
            listOf("on-boundary", "119-days", "future"),
            HistoryRetention.retain(records, now).map { it.id },
        )
    }

    @Test
    fun noRecordCountLimit() {
        val records = (1..1000).map { record("r$it", now - it * 1000) }
        assertEquals(1000, HistoryRetention.retain(records, now).size)
    }

    @Test
    fun keepsOriginalOrder() {
        val records = listOf(
            record("new", now),
            record("mid", now - 60 * dayMs),
            record("mid2", now - 61 * dayMs),
        )
        assertEquals(
            listOf("new", "mid", "mid2"),
            HistoryRetention.retain(records, now).map { it.id },
        )
    }

    @Test
    fun emptyAndAllExpired() {
        assertTrue(HistoryRetention.retain(emptyList(), now).isEmpty())
        assertTrue(
            HistoryRetention.retain(
                listOf(record("old", now - 121 * dayMs)),
                now,
            ).isEmpty(),
        )
    }

    @Test
    fun supportsCustomDays() {
        val records = listOf(
            record("8-days", now - 8 * dayMs),
            record("6-days", now - 6 * dayMs),
        )
        assertEquals(listOf("6-days"), HistoryRetention.retain(records, now, days = 7).map { it.id })
    }
}
