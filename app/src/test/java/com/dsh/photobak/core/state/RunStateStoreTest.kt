package com.dsh.photobak.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 写入语义与 v1 `RunStatus` 等价：150ms 节流、并行帧规则、改名只作用匹配任务、
 * 结束清空。时钟注入，不依赖真实等待。
 */
class RunStateStoreTest {

    private var now = 1_000L
    private fun newStore() = RunStateStore(clock = { now }, emitIntervalMs = 150)

    @Test
    fun `start 写入扫描态并清除该任务排队`() {
        val store = newStore()
        store.setQueued(listOf("p1", "p2"))
        store.start("p1", "相册备份")
        val live = store.live.value!!
        assertEquals("p1", live.profileId)
        assertEquals("相册备份", live.profileName)
        assertEquals(RunState.Phase.SCAN, live.phase)
        assertEquals(setOf("p2"), store.queued.value)
        assertTrue(store.running)
    }

    @Test
    fun `未开始时 beginFile 与 bytes 不产生状态`() {
        val store = newStore()
        store.beginFile(1, 3, "a.jpg", 100)
        store.bytes(50)
        store.parallel(1, 3, "wave", 10, 100)
        assertNull(store.live.value)
        assertFalse(store.running)
    }

    @Test
    fun `beginFile 重置节流并进入上传态`() {
        val store = newStore()
        store.start("p1", "A")
        store.beginFile(1, 1, "a.jpg", 1_000)
        store.bytes(100)
        now = 2_000L
        store.beginFile(2, 5, "b.mp4", 100)
        val live = store.live.value!!
        assertEquals(RunState.Phase.UPLOAD, live.phase)
        assertEquals(2, live.index)
        assertEquals(5, live.total)
        assertEquals("b.mp4", live.fileName)
        assertEquals(0L, live.bytesDone)
        assertEquals(100L, live.bytesTotal)
        assertEquals(2_000L, live.fileStartedAt)
        assertFalse(live.concurrent)
    }

    @Test
    fun `bytes 在150毫秒内节流 到点后放行`() {
        val store = newStore()
        store.start("p1", "A")
        store.beginFile(1, 1, "a.jpg", 1_000)
        store.bytes(100)
        assertEquals(100L, store.live.value!!.bytesDone)

        now = 1_100L
        store.bytes(200)
        assertEquals(100L, store.live.value!!.bytesDone)

        now = 1_150L
        store.bytes(300)
        assertEquals(300L, store.live.value!!.bytesDone)
    }

    @Test
    fun `parallel 非 reset 节流 reset 立即发帧并重置速率计时`() {
        val store = newStore()
        store.start("p1", "A")

        store.parallel(1, 3, "波 1", 0, 300, reset = true)
        val first = store.live.value!!
        assertEquals(RunState.Phase.UPLOAD, first.phase)
        assertTrue(first.concurrent)
        assertEquals(1_000L, first.fileStartedAt)
        assertEquals(0L, first.bytesDone)

        // reset 把节流计时清零：紧随其后的非 reset 帧立即生效，且不重置 fileStartedAt
        store.parallel(1, 3, "波 1", 50, 300)
        assertEquals(50L, store.live.value!!.bytesDone)
        assertEquals(1_000L, store.live.value!!.fileStartedAt)

        now = 1_100L
        store.parallel(1, 3, "波 1", 90, 300)
        assertEquals(50L, store.live.value!!.bytesDone)

        now = 1_200L
        store.parallel(1, 3, "波 1", 120, 300)
        assertEquals(120L, store.live.value!!.bytesDone)

        // 下一波 reset：立即发帧并重置速率计时
        now = 1_210L
        store.parallel(4, 6, "波 2", 0, 200, reset = true)
        val second = store.live.value!!
        assertEquals("波 2", second.fileName)
        assertEquals(4, second.index)
        assertEquals(1_210L, second.fileStartedAt)
    }

    @Test
    fun `rename 只对匹配任务生效`() {
        val store = newStore()
        store.start("p1", "旧名")
        store.rename("p2", "新名")
        assertEquals("旧名", store.live.value!!.profileName)
        store.rename("p1", "新名")
        assertEquals("新名", store.live.value!!.profileName)
    }

    @Test
    fun `markPaused 反映暂停态 finish 清空全部`() {
        val store = newStore()
        store.start("p1", "A")
        store.markPaused(true)
        assertTrue(store.isPaused)
        store.markPaused(false)
        assertFalse(store.isPaused)
        store.markPaused(true)
        store.finish()
        assertNull(store.live.value)
        assertFalse(store.running)
        assertFalse(store.isPaused)
    }

    @Test
    fun `finish 复位节流 下一轮立即出帧`() {
        val store = newStore()
        store.start("p1", "A")
        store.beginFile(1, 1, "a", 100)
        store.bytes(10)
        store.finish()

        now = 1_010L
        store.start("p2", "B")
        store.beginFile(1, 1, "b", 100)
        store.bytes(40)
        assertEquals(40L, store.live.value!!.bytesDone)
    }

    @Test
    fun `两个实例互不影响`() {
        val a = newStore()
        val b = newStore()
        a.start("p1", "A")
        a.beginFile(1, 1, "a", 10)
        a.bytes(5)
        assertNotNull(a.live.value)
        assertNull(b.live.value)
        b.setQueued(listOf("x"))
        assertTrue(a.queued.value.isEmpty())
        assertEquals(setOf("x"), b.queued.value)
        b.clearQueued()
        assertTrue(b.queued.value.isEmpty())
    }
}
