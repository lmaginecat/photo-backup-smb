package com.dsh.photobak.util

import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 僵尸「进行中」记录（进程被杀）不能一直挂在界面上。 */
class BackupStateTest {

    private val now = 1_800_000_000_000L

    private fun record(status: BackupStatus, startedAt: Long) = BackupRecord(
        id = "r1",
        profileId = "p1",
        profileName = "Camera",
        sourceLabel = "相册 · Camera",
        targetPath = "\\\\nas\\share",
        trigger = "手动",
        startedAt = startedAt,
        status = status,
    )

    @Test
    fun `刚开始的进行中记录不算中断`() {
        val r = record(BackupStatus.RUNNING, now - 5_000)
        assertFalse(BackupState.isInterrupted(r, now, liveProfileId = null))
        assertEquals("备份中", BackupState.label(r, now, liveProfileId = null))
    }

    @Test
    fun `没有任何任务在跑时 残留的进行中记录会变已中断`() {
        // 真机现象：批量备份跑到一半被 force-stop，后面几个任务永远显示「备份中」
        val r = record(BackupStatus.RUNNING, now - 60_000)
        assertTrue(BackupState.isInterrupted(r, now, liveProfileId = null))
        assertEquals("已中断", BackupState.label(r, now, liveProfileId = null))
    }

    @Test
    fun `正在跑的任务不会因为跑得久被误判`() {
        // 531 MB 的视频传了近三分钟，时间超了也要显示备份中
        val r = record(BackupStatus.RUNNING, now - 5 * 60_000)
        assertFalse(BackupState.isInterrupted(r, now, liveProfileId = "p1"))
        assertEquals("备份中", BackupState.label(r, now, liveProfileId = "p1"))
    }

    @Test
    fun `别的任务在跑时 自己的残留记录仍算已中断`() {
        val r = record(BackupStatus.RUNNING, now - 5 * 60_000)
        assertTrue(BackupState.isInterrupted(r, now, liveProfileId = "p2"))
        assertEquals("已中断", BackupState.label(r, now, liveProfileId = "p2"))
    }

    @Test
    fun `超时的进行中记录算中断`() {
        val r = record(BackupStatus.RUNNING, now - BackupState.STALE_MS - 1)
        assertTrue(BackupState.isInterrupted(r, now, liveProfileId = null))
        assertEquals("已中断", BackupState.label(r, now, liveProfileId = null))

        // 但如果实时状态说它就在跑（超长任务），以实时状态为准
        assertFalse(BackupState.isInterrupted(r, now, liveProfileId = "p1"))
    }

    @Test
    fun `已结束的记录不会被误判`() {
        val r = record(BackupStatus.SUCCESS, now - BackupState.STALE_MS * 3)
        assertFalse(BackupState.isInterrupted(r, now, liveProfileId = null))
        assertEquals("空闲", BackupState.label(r, now, liveProfileId = null))
    }

    @Test
    fun `失败记录显示异常`() {
        val r = record(BackupStatus.FAILED, now - 1000)
        assertEquals("异常", BackupState.label(r, now, liveProfileId = null))
    }

    @Test
    fun `没有记录时显示未执行`() {
        assertEquals("未执行", BackupState.label(null, now, liveProfileId = null))
    }
}
