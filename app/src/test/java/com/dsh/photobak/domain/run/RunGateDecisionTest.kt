package com.dsh.photobak.domain.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunGateDecisionTest {

    @Test
    fun `reachable allows every entry`() {
        RunGateDecision.Entry.values().forEach { entry ->
            val decision = RunGateDecision.decide(true, entry)
            assertTrue(decision.allowed)
            assertEquals("", decision.message)
        }
    }

    @Test
    fun `unreachable blocks every entry with actionable message`() {
        RunGateDecision.Entry.values().forEach { entry ->
            val decision = RunGateDecision.decide(false, entry)
            assertFalse(decision.allowed)
            assertTrue(decision.message.contains(entry.label))
            assertTrue(decision.message.contains("连不到备份服务器"))
        }
    }

    @Test
    fun `message names the specific entry`() {
        assertEquals(
            "连不到备份服务器，一键执行未执行（请确认已连到服务器所在网络）",
            RunGateDecision.decide(false, RunGateDecision.Entry.BATCH).message
        )
    }
}
