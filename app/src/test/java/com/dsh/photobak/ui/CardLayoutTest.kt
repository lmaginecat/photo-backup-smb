package com.dsh.photobak.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardLayoutTest {

    @Test
    fun idleKeepsAllSlotsReserved() {
        val s = CardLayout.slots(CardLayout.State.IDLE)
        assertEquals(CardLayout.INVISIBLE, s.badge)
        assertEquals(CardLayout.INVISIBLE, s.progress)
        assertEquals(CardLayout.INVISIBLE, s.runText)
    }

    @Test
    fun queuedShowsBadgeOnly() {
        val s = CardLayout.slots(CardLayout.State.QUEUED)
        assertEquals(CardLayout.VISIBLE, s.badge)
        assertEquals(CardLayout.INVISIBLE, s.progress)
        assertEquals(CardLayout.INVISIBLE, s.runText)
    }

    @Test
    fun runningShowsBadgeProgressAndText() {
        val s = CardLayout.slots(CardLayout.State.RUNNING)
        assertEquals(CardLayout.VISIBLE, s.badge)
        assertEquals(CardLayout.VISIBLE, s.progress)
        assertEquals(CardLayout.VISIBLE, s.runText)
    }

    @Test
    fun doneReturnsToIdleReservation() {
        val s = CardLayout.slots(CardLayout.State.DONE)
        assertEquals(CardLayout.INVISIBLE, s.badge)
        assertEquals(CardLayout.INVISIBLE, s.progress)
        assertEquals(CardLayout.INVISIBLE, s.runText)
    }

    @Test
    fun noStateUsesGone() {
        for (state in CardLayout.State.values()) {
            val s = CardLayout.slots(state)
            assertFalse("badge must not be GONE for $state", s.badge == CardLayout.GONE)
            assertFalse("progress must not be GONE for $state", s.progress == CardLayout.GONE)
            assertFalse("runText must not be GONE for $state", s.runText == CardLayout.GONE)
            assertTrue("layout must be stable for $state", CardLayout.isStable(state))
        }
    }

    @Test
    fun everyStateHasSameLayoutFingerprint() {
        val fingerprints = CardLayout.State.values().map { CardLayout.fingerprint(it) }
        assertEquals(setOf("111"), fingerprints.toSet())
        val counts = CardLayout.State.values().map { CardLayout.occupiedSlotCount(it) }
        assertEquals(setOf(3), counts.toSet())
    }
}
