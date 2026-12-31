package com.dsh.photobak.core.event

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 备份完成信号：替代 v1 `BackupEvents` 全局 object，实例隔离、时钟可注入。 */
class FinishedSignalTest {

    @Test
    fun `初始值为0表示从未完成`() {
        assertEquals(0L, FinishedSignal(clock = { 5L }).finishedAt.value)
    }

    @Test
    fun `通知完成后更新为注入时钟的值`() {
        val signal = FinishedSignal(clock = { 5L })
        signal.notifyFinished()
        assertEquals(5L, signal.finishedAt.value)
    }

    @Test
    fun `两个实例互不影响`() {
        val a = FinishedSignal(clock = { 5L })
        val b = FinishedSignal(clock = { 9L })
        assertNotSame(a, b)
        a.notifyFinished()
        assertEquals(5L, a.finishedAt.value)
        assertEquals(0L, b.finishedAt.value)
        assertTrue(b.finishedAt.value == 0L)
    }
}
