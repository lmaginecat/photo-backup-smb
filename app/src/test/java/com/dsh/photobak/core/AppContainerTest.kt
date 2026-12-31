package com.dsh.photobak.core

import com.dsh.photobak.core.state.RunState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppContainerTest {

    @Test
    fun `容器为每个实例提供独立的运行状态与暂停控制`() {
        val a = AppContainer(clock = { 1_000L })
        val b = AppContainer(clock = { 2_000L })
        assertNotSame(a.runState, b.runState)
        assertNotSame(a.pause, b.pause)

        a.runState.start("p1", "任务一")
        a.runState.beginFile(1, 1, "a.jpg", 10)
        assertNotNull(a.runState.live.value)
        assertNull(b.runState.live.value)

        val live = a.runState.live.value!!
        assertEquals(RunState.Phase.UPLOAD, live.phase)
        assertEquals(1_000L, live.fileStartedAt)
    }

    @Test
    fun `默认时钟取系统时间`() {
        val container = AppContainer()
        val before = System.currentTimeMillis()
        container.runState.start("p1", "任务")
        container.runState.beginFile(1, 1, "a.jpg", 10)
        val after = System.currentTimeMillis()
        val started = container.runState.live.value!!.fileStartedAt
        assertTrue(started in before..after)
    }
}
