package com.dsh.photobak.core.state

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 运行协调器：迁移自 v1 `RunStatusTest`，逐条语义等价。
 *
 * 与 v1 的差异：状态是实例字段而非进程级 object，每个用例 new 一个协调器即可，
 * 不需要 `@After` 清理全局状态。
 */
class RunCoordinatorTest {

    private fun coordinator() = RunCoordinator(clock = { 1_000L })

    @Test
    fun `开始执行时该任务从排队集合里移除`() {
        val run = coordinator()
        run.setQueued(listOf("p1", "p2"))
        run.start("p1", "相机")
        assertEquals(setOf("p2"), run.queued.value)
        assertEquals("p1", run.live.value?.profileId)
    }

    @Test
    fun `执行期间改名会同步到实时状态`() {
        val run = coordinator()
        run.start("p1", "相机")
        run.rename("p1", "相机（新）")
        assertEquals("相机（新）", run.live.value?.profileName)
        // 别的任务改名不应该动到当前这次执行
        run.rename("p2", "无关")
        assertEquals("相机（新）", run.live.value?.profileName)
    }

    @Test
    fun `结束后实时状态清空 排队状态由服务单独管理`() {
        val run = coordinator()
        run.setQueued(listOf("p2"))
        run.start("p1", "相机")
        run.finish()
        assertNull(run.live.value)
        assertFalse(run.running)
        assertEquals(setOf("p2"), run.queued.value)
    }

    @Test
    fun `暂停与继续会同步到实时状态`() {
        val run = coordinator()
        run.start("p1", "相机")
        assertTrue(run.pause())
        assertTrue(run.isPaused)
        assertTrue(run.live.value!!.paused)
        // 重复暂停不让状态回退
        assertFalse(run.pause())

        assertTrue(run.resume())
        assertFalse(run.isPaused)
        assertFalse(run.live.value!!.paused)
        assertFalse(run.resume())
    }

    @Test
    fun `没有任务在执行时不能暂停`() {
        val run = coordinator()
        assertFalse(run.pause())
        assertFalse(run.resume())
        assertFalse(run.abortPaused())
        assertFalse(run.isPaused)
    }

    @Test
    fun `暂停期间改名不会丢失暂停标记`() {
        val run = coordinator()
        run.start("p1", "相机")
        assertTrue(run.pause())
        run.rename("p1", "相机（新）")
        assertEquals("相机（新）", run.live.value?.profileName)
        assertTrue(run.live.value!!.paused)
    }

    @Test
    fun `手动停止会中止运行并给出专属文案`() = runBlocking {
        val run = coordinator()
        run.start("p1", "相机")
        assertTrue(run.stop())
        assertFalse(run.isPaused)
        assertFalse(run.awaitResume())
        assertEquals("已手动停止", run.stopMessage())
        // 停止标记在下一轮开始/结束清理前持续，重复停止无意义
        assertFalse(run.stop())
        // 停止后到本轮收尾前不能继续暂停
        assertFalse(run.pause())

        run.finish()
        assertNull(run.live.value)
        assertTrue(run.awaitResume())
    }

    @Test
    fun `暂停中也可以直接停止`() = runBlocking {
        val run = coordinator()
        run.start("p1", "相机")
        assertTrue(run.pause())
        assertTrue(run.stop())
        assertFalse(run.live.value!!.paused)
        assertFalse(run.awaitResume())
        assertEquals("已手动停止", run.stopMessage())
    }

    @Test
    fun `没有任务时停止返回 false`() {
        val run = coordinator()
        assertFalse(run.stop())
    }

    @Test
    fun `手动停止在批次内跨任务保持直到新批次开始`() {
        val run = coordinator()
        run.start("p1", "相机")
        assertTrue(run.stop())
        assertTrue(run.isStopLatched)

        // 当前任务收尾 finish 后，剩余任务仍应被停止标记拦住
        run.finish()
        assertTrue(run.isStopLatched)
        assertEquals("已手动停止", run.stopMessage())

        // 新批次开始时才清除标记，后续任务可正常暂停/继续
        run.clearStopLatch()
        assertFalse(run.isStopLatched)
        run.start("p2", "截图")
        assertTrue(run.pause())
        assertTrue(run.isPaused)
    }

    @Test
    fun `暂停期间服务停止会中止等待并清除暂停标记 下一轮可重新开始`() = runBlocking {
        val run = coordinator()
        run.start("p1", "相机")
        assertTrue(run.pause())
        assertTrue(run.abortPaused())
        assertFalse(run.isPaused)
        assertFalse(run.live.value!!.paused)
        // 被中止：挂起中的检查点会收到 false 并退出
        assertFalse(run.awaitResume())
        // 清理后（finish/start）恢复为可运行状态
        run.finish()
        assertTrue(run.awaitResume())
        run.start("p2", "截图")
        assertTrue(run.pause())
        assertTrue(run.isPaused)
    }

    @Test
    fun `暂停期间服务停止的收尾文案区别于手动停止`() = runBlocking {
        val run = coordinator()
        run.start("p1", "相机")
        assertTrue(run.pause())
        assertTrue(run.abortPaused())
        assertEquals("已停止（暂停期间后台服务已关闭）", run.stopMessage())
        assertFalse(run.awaitResume())
    }

    @Test
    fun `两个协调器实例互不影响`() {
        val a = coordinator()
        val b = coordinator()
        a.start("p1", "任务一")
        assertTrue(a.pause())
        assertNull(b.live.value)
        assertFalse(b.pause())
        assertFalse(b.isPaused)

        a.stop()
        assertTrue(a.isStopLatched)
        assertFalse(b.isStopLatched)
        assertFalse(b.running)
    }
}
