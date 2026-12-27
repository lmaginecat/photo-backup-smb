package com.dsh.photobak.util

import com.dsh.photobak.data.BackupRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryRefreshTest {

    private val old = listOf(record("old"))
    private val fresh = listOf(record("new"))

    private fun record(id: String) = BackupRecord(
        id = id,
        profileId = "p",
        profileName = "任务",
        sourceLabel = "相册",
        targetPath = "\\\\host\\share",
        trigger = "手动",
        startedAt = 1L,
    )

    @Test
    fun `manual success replaces list and toasts`() {
        val applied = HistoryRefresh.apply(
            old,
            HistoryRefresh.Result(fresh, null),
            manual = true,
        )
        assertSame(fresh, applied.records)
        assertEquals("已刷新", applied.toast)
        assertFalse(applied.failed)
    }

    @Test
    fun `initial success replaces list without toast`() {
        val applied = HistoryRefresh.apply(
            old,
            HistoryRefresh.Result(fresh, null),
            manual = false,
        )
        assertSame(fresh, applied.records)
        assertEquals(null, applied.toast)
        assertFalse(applied.failed)
    }

    @Test
    fun `manual failure keeps old list and reports error`() {
        val applied = HistoryRefresh.apply(
            old,
            HistoryRefresh.Result(null, "磁盘读取异常"),
            manual = true,
        )
        assertTrue("失败时不得清空用户眼前的列表", applied.records === old)
        assertEquals("刷新失败：磁盘读取异常", applied.toast)
        assertTrue(applied.failed)
    }

    @Test
    fun `initial failure keeps old list and reports error`() {
        val applied = HistoryRefresh.apply(
            old,
            HistoryRefresh.Result(null, "文件损坏"),
            manual = false,
        )
        assertSame(old, applied.records)
        assertEquals("读取备份记录失败：文件损坏", applied.toast)
        assertTrue(applied.failed)
    }

    @Test
    fun `blank error text falls back to unknown`() {
        val applied = HistoryRefresh.apply(
            old,
            HistoryRefresh.Result(null, "  "),
            manual = true,
        )
        assertEquals("刷新失败：未知错误", applied.toast)
    }

    @Test
    fun `null records without error counts as failure`() {
        val applied = HistoryRefresh.apply(old, HistoryRefresh.Result(null, null), true)
        assertSame(old, applied.records)
        assertTrue(applied.failed)
    }
}
