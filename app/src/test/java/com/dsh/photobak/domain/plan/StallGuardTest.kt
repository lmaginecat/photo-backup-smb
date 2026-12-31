package com.dsh.photobak.domain.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 卡死看门狗：超过阈值无进展才判停滞，progress 会重新计时。 */
class StallGuardTest {

    @Test
    fun `未到阈值不算停滞`() {
        var now = 1_000L
        val guard = StallGuard(limitMs = 5_000L, now = { now }, startedAt = 1_000L)
        assertFalse(guard.stalled())
        now = 5_999L
        assertFalse(guard.stalled())
        assertEquals(4_999L, guard.stalledFor())
    }

    @Test
    fun `到达阈值即判停滞`() {
        var now = 1_000L
        val guard = StallGuard(limitMs = 5_000L, now = { now }, startedAt = 1_000L)
        now = 6_000L
        assertTrue(guard.stalled())
        assertEquals(5_000L, guard.stalledFor())
    }

    @Test
    fun `每次进展都会重新计时`() {
        var now = 1_000L
        val guard = StallGuard(limitMs = 5_000L, now = { now }, startedAt = 1_000L)
        now = 5_000L
        guard.progress()
        now = 9_000L
        assertFalse(guard.stalled())
        now = 10_000L
        assertTrue(guard.stalled())
    }

    @Test
    fun `阈值秒数用于错误文案且至少一秒`() {
        assertEquals(60L, StallGuard().limitSeconds())
        assertEquals(1L, StallGuard(limitMs = 300L, now = { 0L }, startedAt = 0L).limitSeconds())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `非法阈值直接拒绝`() {
        StallGuard(limitMs = 0L, now = { 0L }, startedAt = 0L)
    }
}
