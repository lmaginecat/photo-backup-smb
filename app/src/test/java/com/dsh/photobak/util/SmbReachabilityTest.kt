package com.dsh.photobak.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket

class SmbReachabilityTest {

    @Test
    fun onlyEnabledAndReachableStartsService() {
        assertEquals(SmbReachability.Decision.START, SmbReachability.decide(true, true))
        assertEquals(SmbReachability.Decision.KEEP_OFF, SmbReachability.decide(true, false))
        assertEquals(SmbReachability.Decision.KEEP_OFF, SmbReachability.decide(false, true))
        assertEquals(SmbReachability.Decision.KEEP_OFF, SmbReachability.decide(false, false))
    }

    @Test
    fun probeRejectsBlankHostAndBadPort() {
        assertFalse(SmbReachability.probe("", 445, 100))
        assertFalse(SmbReachability.probe("   ", 445, 100))
        assertFalse(SmbReachability.probe("127.0.0.1", 0, 100))
        assertFalse(SmbReachability.probe("127.0.0.1", 70000, 100))
        assertFalse(SmbReachability.probe("127.0.0.1", 445, 0))
    }

    @Test
    fun probeReturnsTrueForOpenPort() {
        val server = ServerSocket(0)
        try {
            assertTrue(SmbReachability.probe("127.0.0.1", server.localPort, 500))
        } finally {
            server.close()
        }
    }

    @Test
    fun probeReturnsFalseForClosedPort() {
        val probePort = ServerSocket(0).use { it.localPort }
        assertFalse(SmbReachability.probe("127.0.0.1", probePort, 200))
    }

    @Test
    fun gateCachesWithinTtl() {
        val gate = ReachabilityGate(ttlMs = 30_000L)
        var calls = 0
        val probe: (String) -> Boolean = { _ -> calls++; true }
        assertTrue(gate.isReachable("192.168.1.1", 1_000L, probe))
        assertTrue(gate.isReachable("192.168.1.1", 20_000L, probe))
        assertEquals(1, calls)
    }

    @Test
    fun gateExpiresAfterTtl() {
        val gate = ReachabilityGate(ttlMs = 30_000L)
        var calls = 0
        val probe: (String) -> Boolean = { _ -> calls++; true }
        assertTrue(gate.isReachable("192.168.1.1", 1_000L, probe))
        assertTrue(gate.isReachable("192.168.1.1", 31_000L, probe))
        assertEquals(2, calls)
    }

    @Test
    fun gateReprobesWhenHostChanges() {
        val gate = ReachabilityGate(ttlMs = 30_000L)
        var calls = 0
        val probe: (String) -> Boolean = { _ -> calls++; true }
        assertTrue(gate.isReachable("192.168.1.1", 1_000L, probe))
        assertTrue(gate.isReachable("192.168.1.2", 2_000L, probe))
        assertEquals(2, calls)
    }

    @Test
    fun gateNeverProbesBlankHostAndInvalidateClears() {
        val gate = ReachabilityGate(ttlMs = 30_000L)
        var calls = 0
        val probe: (String) -> Boolean = { _ -> calls++; true }
        assertFalse(gate.isReachable("", 1_000L, probe))
        assertEquals(0, calls)
        assertTrue(gate.isReachable("h", 1_000L, probe))
        gate.invalidate()
        assertTrue(gate.isReachable("h", 1_001L, probe))
        assertEquals(2, calls)
    }
}
