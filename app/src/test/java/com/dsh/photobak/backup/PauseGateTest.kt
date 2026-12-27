package com.dsh.photobak.backup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手动暂停闸门：核心是「暂停能立刻停住、继续能立刻唤醒、中止必须退出阻塞」。
 * 涉及线程等待，统一用 CountDownLatch + 超时，避免失败时把测试挂死。
 */
class PauseGateTest {

    @Test
    fun `未暂停时检查点立即放行`() {
        val gate = PauseGate()
        assertFalse(gate.isPaused)
        assertTrue(gate.awaitResume())
    }

    @Test
    fun `暂停后检查点阻塞 继续后放行`() {
        val gate = PauseGate()
        assertTrue(gate.pause())
        assertTrue(gate.isPaused)

        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val allowed = AtomicBoolean(false)
        val worker = Thread {
            entered.countDown()
            allowed.set(gate.awaitResume())
            finished.countDown()
        }
        worker.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        // 暂停中：检查点不能返回
        assertFalse(finished.await(200, TimeUnit.MILLISECONDS))
        assertTrue(gate.resume())
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertTrue(allowed.get())
        assertFalse(gate.isPaused)
        worker.join(2_000)
    }

    @Test
    fun `暂停中中止会唤醒阻塞线程并返回 false`() {
        val gate = PauseGate()
        assertTrue(gate.pause())

        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val allowed = AtomicBoolean(true)
        val worker = Thread {
            entered.countDown()
            allowed.set(gate.awaitResume())
            finished.countDown()
        }
        worker.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertFalse(finished.await(200, TimeUnit.MILLISECONDS))

        assertTrue(gate.abort())
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertFalse(allowed.get())
        assertFalse(gate.isPaused)
        worker.join(2_000)
    }

    @Test
    fun `重复暂停 未暂停时继续或中止 都返回 false`() {
        val gate = PauseGate()
        assertFalse(gate.resume())
        assertFalse(gate.abort())

        assertTrue(gate.pause())
        assertFalse(gate.pause())
        assertTrue(gate.resume())
        assertFalse(gate.resume())
        assertFalse(gate.abort())
    }

    @Test
    fun `未暂停时手动停止同样会让检查点退出`() {
        val gate = PauseGate()
        val stopped = gate.stop()
        assertTrue(stopped)
        assertFalse(gate.isPaused)
        // 未暂停的检查点此前立即放行；停止后必须返回 false 让上传循环退出
        assertFalse(gate.awaitResume())
        // 重复停止无效果
        assertFalse(gate.stop())
        // 停止后到下一轮 reset 之前不能暂停
        assertFalse(gate.pause())
        gate.reset()
        assertTrue(gate.awaitResume())
    }

    @Test
    fun `暂停中停止会唤醒阻塞线程并退出`() {
        val gate = PauseGate()
        assertTrue(gate.pause())

        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val allowed = AtomicBoolean(true)
        val worker = Thread {
            entered.countDown()
            allowed.set(gate.awaitResume())
            finished.countDown()
        }
        worker.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertFalse(finished.await(200, TimeUnit.MILLISECONDS))

        assertTrue(gate.stop())
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertFalse(allowed.get())
        assertFalse(gate.isPaused)
        worker.join(2_000)
    }

    @Test
    fun `中止后必须 reset 才能重新暂停`() {
        val gate = PauseGate()
        assertTrue(gate.pause())
        assertTrue(gate.abort())
        assertFalse(gate.awaitResume())
        // 中止标记保留到下一轮真正开始才清除
        assertFalse(gate.pause())

        gate.reset()
        assertTrue(gate.awaitResume())
        assertTrue(gate.pause())
        assertTrue(gate.isPaused)
        assertTrue(gate.resume())
    }
}
