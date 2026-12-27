package com.dsh.photobak.util

import com.dsh.photobak.data.BackupRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryRenderingTest {

    @Test
    fun `first page shows initial limit`() {
        assertEquals(HistoryRendering.INITIAL_LIMIT, HistoryRendering.visibleLimit(0))
    }

    @Test
    fun `each page adds page size`() {
        assertEquals(
            HistoryRendering.INITIAL_LIMIT + HistoryRendering.PAGE_SIZE,
            HistoryRendering.visibleLimit(1)
        )
        assertEquals(
            HistoryRendering.INITIAL_LIMIT + 3 * HistoryRendering.PAGE_SIZE,
            HistoryRendering.visibleLimit(3)
        )
    }

    @Test
    fun `negative pages treated as zero`() {
        assertEquals(HistoryRendering.INITIAL_LIMIT, HistoryRendering.visibleLimit(-5))
    }

    @Test
    fun `hasMore compares total against visible`() {
        assertTrue(HistoryRendering.hasMore(100, 50))
        assertFalse(HistoryRendering.hasMore(50, 50))
        assertFalse(HistoryRendering.hasMore(20, 50))
    }

    @Test
    fun `cache key is stable record id`() {
        val record = BackupRecord(
            id = "fixed-id", profileId = "p1", profileName = "任务",
            sourceLabel = "源", targetPath = "目标", trigger = "手动", startedAt = 1L,
        )
        assertEquals("fixed-id", HistoryRendering.cacheKey(record))
        assertEquals(
            HistoryRendering.cacheKey(record),
            HistoryRendering.cacheKey(record.copy(message = "改了内容"))
        )
    }
}
