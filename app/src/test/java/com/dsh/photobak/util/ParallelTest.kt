package com.dsh.photobak.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ParallelTest {

    @Test
    fun `保持输入顺序返回全部结果`() {
        val items = (1..40).toList()
        val out = Parallel.map(items, threads = 4) { it * it }
        assertEquals(items.map { it * it }, out)
    }

    @Test
    fun `空列表与单元素不创建线程池也能工作`() {
        assertEquals(emptyList<Int>(), Parallel.map(emptyList<Int>(), 4) { it + 1 })
        assertEquals(listOf(2), Parallel.map(listOf(1), 4) { it + 1 })
    }

    @Test
    fun `多线程确实并发执行`() {
        val threads = 4
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val out = Parallel.map((1..12).toList(), threads) {
            val now = active.incrementAndGet()
            peak.updateAndGet { prev -> maxOf(prev, now) }
            Thread.sleep(20)
            active.decrementAndGet()
            it
        }
        assertEquals((1..12).toList(), out)
        // 12 个 20ms 任务，串行至少 240ms；并发应至少出现 2 路并行
        org.junit.Assert.assertTrue("peak=$peak", peak.get() >= 2)
    }
}
