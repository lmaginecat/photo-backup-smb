package com.dsh.photobak.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 迁移自 `LiveRun` 的纯计算部分：百分比、是否有确定进度、瞬时速率。 */
class RunStateTest {

    private fun upload(
        index: Int,
        total: Int,
        bytesDone: Long = 0,
        bytesTotal: Long = 0,
        fileStartedAt: Long = 0,
    ) = RunState(
        profileId = "p",
        profileName = "任务",
        phase = RunState.Phase.UPLOAD,
        index = index,
        total = total,
        bytesDone = bytesDone,
        bytesTotal = bytesTotal,
        fileStartedAt = fileStartedAt,
    )

    @Test
    fun `文件百分比 无总量为0 并封顶100`() {
        assertEquals(0, upload(1, 1, bytesDone = 50, bytesTotal = 0).filePercent)
        assertEquals(50, upload(1, 1, bytesDone = 50, bytesTotal = 100).filePercent)
        assertEquals(100, upload(1, 1, bytesDone = 200, bytesTotal = 100).filePercent)
    }

    @Test
    fun `总体进度 已完成项加当前文件比例`() {
        assertEquals(12, upload(1, 4, 50, 100).percent)
        assertEquals(62, upload(3, 4, 50, 100).percent)
        assertEquals(25, upload(2, 4, 0, 0).percent)
        assertEquals(0, upload(1, 0, 50, 100).percent)
    }

    @Test
    fun `只有上传阶段有确定百分比`() {
        assertTrue(upload(1, 1).hasPercent)
        assertFalse(upload(1, 0).hasPercent)
        assertFalse(RunState("p", "n", RunState.Phase.SCAN, total = 5).hasPercent)
        assertFalse(RunState("p", "n", RunState.Phase.CHECK, total = 5).hasPercent)
    }

    @Test
    fun `瞬时速率 样本不足800毫秒或零字节返回0`() {
        val state = upload(1, 1, bytesDone = 1_000, bytesTotal = 10_000, fileStartedAt = 10_000)
        assertEquals(0L, state.bytesPerSecond(10_799))
        assertEquals(1_000L, state.bytesPerSecond(11_000))
        assertEquals(0L, upload(1, 1, bytesDone = 0, bytesTotal = 100, fileStartedAt = 0).bytesPerSecond(5_000))
    }
}
