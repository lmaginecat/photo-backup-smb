package com.dsh.photobak.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 服务繁忙时的请求排队。
 *
 * 真实故障：打开 App 时先发出 5 个「自动执行」请求，紧接着服务注册网络回调
 * 触发了整轮备份，5 个请求全部被 `running` 挡掉（旧实现直接 return），
 * 历史记录里连一条都没留下。用户侧的感受就是"开关是开的，但从来没执行过"。
 */
class TriggerQueueTest {

    @Test
    fun `空队列取不出批次`() {
        assertNull(TriggerQueue().drain())
    }

    @Test
    fun `入队后能整批取出并清空`() {
        val queue = TriggerQueue()
        assertTrue(queue.offer("打开 App", listOf("a", "b"), forceAll = false))
        assertEquals(2, queue.size)

        val batch = queue.drain()!!
        assertEquals("打开 App", batch.trigger)
        assertEquals(listOf("a", "b"), batch.profileIds)
        assertFalse(batch.forceAll)
        assertTrue(queue.isEmpty)
        assertNull(queue.drain())
    }

    @Test
    fun `同一任务重复入队只保留一次`() {
        val queue = TriggerQueue()
        assertTrue(queue.offer("手动", listOf("a"), forceAll = false))
        assertFalse(queue.offer("手动", listOf("a"), forceAll = false))
        assertEquals(listOf("a"), queue.drain()!!.profileIds)
    }

    @Test
    fun `多个任务合并成一批且保持到达顺序`() {
        val queue = TriggerQueue()
        queue.offer("打开 App", listOf("a"), forceAll = false)
        queue.offer("手动", listOf("b", "c"), forceAll = false)

        val batch = queue.drain()!!
        // 触发来源取最早那次：它就是这一批的起因
        assertEquals("打开 App", batch.trigger)
        assertEquals(listOf("a", "b", "c"), batch.profileIds)
    }

    @Test
    fun `任一全量请求会把整批标记为全量`() {
        val queue = TriggerQueue()
        queue.offer("手动", listOf("a"), forceAll = false)
        queue.offer("手动-全量", listOf("b"), forceAll = true)
        assertTrue(queue.drain()!!.forceAll)

        // 反过来：先全量再增量，批次仍然是全量
        queue.offer("手动-全量", listOf("a"), forceAll = true)
        queue.offer("手动", listOf("b"), forceAll = false)
        assertTrue(queue.drain()!!.forceAll)
    }

    @Test
    fun `重复任务带来的全量标记不算无效入队`() {
        val queue = TriggerQueue()
        queue.offer("手动", listOf("a"), forceAll = false)
        // 同一个任务又来一次全量：id 没新增，但语义变了，必须算入队并保留全量标记
        assertTrue(queue.offer("手动-全量", listOf("a"), forceAll = true))

        val batch = queue.drain()!!
        assertEquals(listOf("a"), batch.profileIds)
        assertTrue(batch.forceAll)
    }

    @Test
    fun `手动标记入队后原样传给批次并重置`() {
        val queue = TriggerQueue()
        assertTrue(queue.offer("一键执行", listOf("a", "b"), forceAll = false, manual = true))

        val batch = queue.drain()!!
        assertTrue(batch.manual)
        assertEquals(listOf("a", "b"), batch.profileIds)

        queue.offer("打开 App", listOf("c"), forceAll = false)
        assertFalse(queue.drain()!!.manual)
    }

    @Test
    fun `自动请求先入队后被手动点名会升级为手动`() {
        val queue = TriggerQueue()
        queue.offer("打开 App", listOf("a"), forceAll = false, manual = false)
        // 同一任务被用户手动点名：即使 id 没新增，也必须升级为手动（忽略 Wi-Fi / 充电条件）
        assertTrue(queue.offer("手动", listOf("a"), forceAll = false, manual = true))

        val batch = queue.drain()!!
        assertEquals(listOf("a"), batch.profileIds)
        assertTrue(batch.manual)
    }

    @Test
    fun `同批混合自动与手动请求时按手动执行`() {
        val queue = TriggerQueue()
        queue.offer("打开 App", listOf("a"), forceAll = false, manual = false)
        queue.offer("一键执行", listOf("b"), forceAll = false, manual = true)

        assertTrue(queue.drain()!!.manual)
    }
}
