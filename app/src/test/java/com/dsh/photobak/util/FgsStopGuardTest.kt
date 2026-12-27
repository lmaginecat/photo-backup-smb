package com.dsh.photobak.util

import org.junit.Assert.assertEquals
import org.junit.Test

class FgsStopGuardTest {

    @Test
    fun `just entered foreground - waits full window`() {
        assertEquals(FgsStopGuard.SAFE_WINDOW_MS, FgsStopGuard.remainingDelayMs(1_000L, 1_000L))
    }

    @Test
    fun `mid window - waits remainder`() {
        assertEquals(2_000L, FgsStopGuard.remainingDelayMs(1_000L, 5_000L))
    }

    @Test
    fun `at window boundary - can stop`() {
        assertEquals(0L, FgsStopGuard.remainingDelayMs(1_000L, 1_000L + FgsStopGuard.SAFE_WINDOW_MS))
    }

    @Test
    fun `well past window - can stop`() {
        assertEquals(0L, FgsStopGuard.remainingDelayMs(1_000L, 50_000L))
    }

    @Test
    fun `never foregrounded - no delay`() {
        assertEquals(0L, FgsStopGuard.remainingDelayMs(0L, 1_000L))
    }

    @Test
    fun `clock went backwards - treats as just started`() {
        assertEquals(FgsStopGuard.SAFE_WINDOW_MS, FgsStopGuard.remainingDelayMs(5_000L, 1_000L))
    }

    @Test
    fun `custom window respected`() {
        assertEquals(500L, FgsStopGuard.remainingDelayMs(100L, 600L, 1_000L))
        assertEquals(0L, FgsStopGuard.remainingDelayMs(100L, 1_100L, 1_000L))
    }

    @Test
    fun `non positive window - no delay`() {
        assertEquals(0L, FgsStopGuard.remainingDelayMs(1_000L, 1_000L, 0L))
    }
}
