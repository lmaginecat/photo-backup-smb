package com.dsh.photobak.backup

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 全局实时状态：执行中改名、排队状态、暂停/继续、开跑时自动摘掉"排队中"。 */
class RunStatusTest {

    @After
    fun tearDown() {
        RunStatus.finish()
        RunStatus.clearStopLatch()
        RunStatus.clearQueued()
    }

    @Test
    fun `开始执行时该任务从排队集合里移除`() {
        RunStatus.setQueued(listOf("p1", "p2"))
        RunStatus.start("p1", "相机")
        assertEquals(setOf("p2"), RunStatus.queued.value)
        assertEquals("p1", RunStatus.live.value?.profileId)
    }

    @Test
    fun `执行期间改名会同步到实时状态`() {
        RunStatus.start("p1", "相机")
        RunStatus.rename("p1", "相机（新）")
        assertEquals("相机（新）", RunStatus.live.value?.profileName)
        // 别的任务改名不应该动到当前这次执行
        RunStatus.rename("p2", "无关")
        assertEquals("相机（新）", RunStatus.live.value?.profileName)
    }

    @Test
    fun `结束后实时状态清空 排队状态由服务单独管理`() {
        RunStatus.setQueued(listOf("p2"))
        RunStatus.start("p1", "相机")
        RunStatus.finish()
        assertNull(RunStatus.live.value)
        assertFalse(RunStatus.running)
        assertEquals(setOf("p2"), RunStatus.queued.value)
    }

    @Test
    fun `暂停与继续会同步到实时状态`() {
        RunStatus.start("p1", "相机")
        assertTrue(RunStatus.pause())
        assertTrue(RunStatus.isPaused)
        assertTrue(RunStatus.live.value!!.paused)
        // 重复暂停不让状态回退
        assertFalse(RunStatus.pause())

        assertTrue(RunStatus.resume())
        assertFalse(RunStatus.isPaused)
        assertFalse(RunStatus.live.value!!.paused)
        assertFalse(RunStatus.resume())
    }

    @Test
    fun `没有任务在执行时不能暂停`() {
        assertFalse(RunStatus.pause())
        assertFalse(RunStatus.resume())
        assertFalse(RunStatus.abortPaused())
        assertFalse(RunStatus.isPaused)
    }

    @Test
    fun `暂停期间改名不会丢失暂停标记`() {
        RunStatus.start("p1", "相机")
        assertTrue(RunStatus.pause())
        RunStatus.rename("p1", "相机（新）")
        assertEquals("相机（新）", RunStatus.live.value?.profileName)
        assertTrue(RunStatus.live.value!!.paused)
    }

    @Test
    fun `手动停止会中止运行并给出专属文案`() {
        RunStatus.start("p1", "相机")
        assertTrue(RunStatus.stop())
        assertFalse(RunStatus.isPaused)
        assertFalse(RunStatus.awaitResume())
        assertEquals("已手动停止", RunStatus.stopMessage())
        // 停止标记在下一轮开始/结束清理前持续，重复停止无意义
        assertFalse(RunStatus.stop())
        // 停止后到本轮收尾前不能继续暂停
        assertFalse(RunStatus.pause())

        RunStatus.finish()
        assertNull(RunStatus.live.value)
        assertTrue(RunStatus.awaitResume())
    }

    @Test
    fun `暂停中也可以直接停止`() {
        RunStatus.start("p1", "相机")
        assertTrue(RunStatus.pause())
        assertTrue(RunStatus.stop())
        assertFalse(RunStatus.live.value!!.paused)
        assertFalse(RunStatus.awaitResume())
        assertEquals("已手动停止", RunStatus.stopMessage())
    }

    @Test
    fun `没有任务时停止返回 false`() {
        assertFalse(RunStatus.stop())
    }

    @Test
    fun `手动停止在批次内跨任务保持直到新批次开始`() {
        RunStatus.start("p1", "相机")
        assertTrue(RunStatus.stop())
        assertTrue(RunStatus.isStopLatched)

        // 当前任务收尾 finish 后，剩余任务仍应被停止标记拦住
        RunStatus.finish()
        assertTrue(RunStatus.isStopLatched)
        assertEquals("已手动停止", RunStatus.stopMessage())

        // 新批次开始时才清除标记，后续任务可正常暂停/继续
        RunStatus.clearStopLatch()
        assertFalse(RunStatus.isStopLatched)
        RunStatus.start("p2", "截图")
        assertTrue(RunStatus.pause())
        assertTrue(RunStatus.isPaused)
    }

    @Test
    fun `暂停期间服务停止会中止等待并清除暂停标记 下一轮可重新开始`() {
        RunStatus.start("p1", "相机")
        assertTrue(RunStatus.pause())
        assertTrue(RunStatus.abortPaused())
        assertFalse(RunStatus.isPaused)
        assertFalse(RunStatus.live.value!!.paused)
        // 被中止：阻塞中的检查点会收到 false 并退出
        assertFalse(RunStatus.awaitResume())
        // 清理后（finish/start）恢复为可运行状态
        RunStatus.finish()
        assertTrue(RunStatus.awaitResume())
        RunStatus.start("p2", "截图")
        assertTrue(RunStatus.pause())
        assertTrue(RunStatus.isPaused)
    }
}
