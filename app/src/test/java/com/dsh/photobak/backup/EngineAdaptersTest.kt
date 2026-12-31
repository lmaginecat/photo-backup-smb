package com.dsh.photobak.backup

import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.core.state.RunState
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 生产适配层（AndroidEngine.kt）中不依赖 Android 的两个端口适配器：
 * `CoordinatorTracker` 与 `CoordinatorControl`。
 *
 * 其余适配（SmbClient / Store / scan）仍由真机冒烟覆盖（审核发现 F4 的纯 JVM 部分先补这里）。
 */
class EngineAdaptersTest {

    @Test
    fun `tracker 把进度事件写入协调器`() {
        val run = RunCoordinator(clock = { 1_000L })
        val tracker = CoordinatorTracker(run)

        tracker.start("p1", "相机")
        assertEquals("p1", run.live.value?.profileId)
        assertEquals("相机", run.live.value?.profileName)
        assertEquals(RunState.Phase.SCAN, run.live.value?.phase)

        tracker.phase(RunState.Phase.CHECK)
        assertEquals(RunState.Phase.CHECK, run.live.value?.phase)

        tracker.beginFile(1, 3, "a.jpg", 500L)
        tracker.bytes(200L)
        assertEquals(RunState.Phase.UPLOAD, run.live.value?.phase)
        assertEquals(200L, run.live.value?.bytesDone)

        tracker.parallel(2, 3, "并行 2 项：b.jpg、c.jpg", 100L, 400L, true)
        assertTrue(run.live.value!!.concurrent)
        assertEquals(100L, run.live.value?.bytesDone)

        tracker.finish()
        assertNull(run.live.value)
    }

    @Test
    fun `control 的 awaitResume 在暂停时挂起 继续后放行`() = runBlocking {
        val run = RunCoordinator(clock = { 1_000L })
        val control = CoordinatorControl(run)

        run.start("p1", "相机")
        // 运行中立即放行（不挂起）
        assertTrue(control.awaitResume())

        run.pause()
        val waiting = async { control.awaitResume() }
        yield()
        assertFalse("暂停期间检查点必须挂起而不是立即返回", waiting.isCompleted)
        run.resume()
        assertTrue(waiting.await())
    }

    @Test
    fun `control 透传停止闩锁 停止文案与中止结果`() = runBlocking {
        val run = RunCoordinator(clock = { 1_000L })
        val control = CoordinatorControl(run)

        run.start("p1", "相机")
        assertFalse(control.stopLatched)

        // 暂停期间服务被停止（abortPaused）→ 不等于手动停止
        run.pause()
        assertTrue(run.abortPaused())
        assertFalse(control.awaitResume())
        assertEquals("已停止（暂停期间后台服务已关闭）", control.stopMessage())
        assertFalse(control.stopLatched)

        // 新一轮手动停止：闩锁跨任务保持，文案为「已手动停止」
        run.finish()
        run.start("p2", "截图")
        run.stop()
        assertTrue(control.stopLatched)
        assertEquals("已手动停止", control.stopMessage())
        assertFalse(control.awaitResume())

        // control.finish 清空实时状态但不清闩锁（由服务开新批次时清）
        control.finish()
        assertNull(run.live.value)
        assertTrue(control.stopLatched)
    }
}
