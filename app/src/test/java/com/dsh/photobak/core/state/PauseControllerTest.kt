package com.dsh.photobak.core.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 与 v1 `PauseGateTest` 同语义的用例集，验证协程挂起版检查点行为等价：
 * 暂停能立刻停住、继续/中止立刻唤醒、未暂停时停止也让检查点退出。
 */
class PauseControllerTest {

    @Test
    fun `未暂停时检查点立即放行`() = runBlocking {
        val c = PauseController()
        assertFalse(c.isPaused)
        assertEquals(PauseController.State.RUNNING, c.state.value)
        assertTrue(c.awaitResume())
    }

    @Test
    fun `暂停后检查点挂起 继续后返回 true`() = runBlocking {
        val c = PauseController()
        assertTrue(c.pause())
        assertTrue(c.isPaused)

        val result = CompletableDeferred<Boolean>()
        val job = launch(Dispatchers.Default) { result.complete(c.awaitResume()) }
        delay(150)
        assertFalse(result.isCompleted)

        assertTrue(c.resume())
        assertTrue(withTimeout(2_000) { result.await() })
        assertFalse(c.isPaused)
        job.join()
    }

    @Test
    fun `暂停中中止会唤醒并返回 false`() = runBlocking {
        val c = PauseController()
        assertTrue(c.pause())

        val result = CompletableDeferred<Boolean>()
        val job = launch(Dispatchers.Default) { result.complete(c.awaitResume()) }
        delay(150)
        assertFalse(result.isCompleted)

        assertTrue(c.abort())
        assertFalse(withTimeout(2_000) { result.await() })
        assertFalse(c.isPaused)
        assertEquals(PauseController.State.ABORTED, c.state.value)
        job.join()
    }

    @Test
    fun `重复暂停 未暂停时继续或中止 都返回 false`() {
        val c = PauseController()
        assertFalse(c.resume())
        assertFalse(c.abort())

        assertTrue(c.pause())
        assertFalse(c.pause())
        assertTrue(c.resume())
        assertFalse(c.resume())
        assertFalse(c.abort())
    }

    @Test
    fun `未暂停时手动停止同样让检查点退出`() = runBlocking {
        val c = PauseController()
        assertTrue(c.stop())
        assertFalse(c.isPaused)
        assertFalse(c.awaitResume())
        // 重复停止无效果
        assertFalse(c.stop())
        // 停止后到下一轮 reset 之前不能暂停
        assertFalse(c.pause())
        c.reset()
        assertTrue(c.awaitResume())
    }

    @Test
    fun `暂停中停止会唤醒并退出`() = runBlocking {
        val c = PauseController()
        assertTrue(c.pause())

        val result = CompletableDeferred<Boolean>()
        val job = launch(Dispatchers.Default) { result.complete(c.awaitResume()) }
        delay(150)
        assertFalse(result.isCompleted)

        assertTrue(c.stop())
        assertFalse(withTimeout(2_000) { result.await() })
        assertFalse(c.isPaused)
        job.join()
    }

    @Test
    fun `中止后必须 reset 才能重新暂停`() = runBlocking {
        val c = PauseController()
        assertTrue(c.pause())
        assertTrue(c.abort())
        assertFalse(c.awaitResume())
        assertFalse(c.pause())

        c.reset()
        assertTrue(c.awaitResume())
        assertTrue(c.pause())
        assertTrue(c.isPaused)
        assertTrue(c.resume())
    }

    @Test
    fun `多个检查点同时等待 继续后全部放行`() = runBlocking {
        val c = PauseController()
        assertTrue(c.pause())

        val r1 = CompletableDeferred<Boolean>()
        val r2 = CompletableDeferred<Boolean>()
        val j1 = launch(Dispatchers.Default) { r1.complete(c.awaitResume()) }
        val j2 = launch(Dispatchers.Default) { r2.complete(c.awaitResume()) }
        delay(150)
        assertFalse(r1.isCompleted)
        assertFalse(r2.isCompleted)

        assertTrue(c.resume())
        assertTrue(withTimeout(2_000) { r1.await() })
        assertTrue(withTimeout(2_000) { r2.await() })
        j1.join()
        j2.join()
    }

    @Test
    fun `取消挂起等待时协程正常取消 状态保持暂停`() = runBlocking {
        val c = PauseController()
        assertTrue(c.pause())

        val cancelled = AtomicBoolean(false)
        val job = launch(Dispatchers.Default) {
            try {
                c.awaitResume()
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled.set(true)
                throw e
            }
        }
        delay(150)
        job.cancel()
        job.join()
        assertTrue(cancelled.get())
        assertTrue(c.isPaused)
    }
}
