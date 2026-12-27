package com.dsh.photobak.ui

/**
 * Layout contract for a task card.
 *
 * Card height must stay constant across IDLE / QUEUED / RUNNING / DONE.
 * The three conditional slots (badge, progress bar, progress text) may only
 * be VISIBLE(0) or INVISIBLE(4); GONE(8) removes the view from measurement and
 * makes the whole card (and every card below it) jump when a run starts/ends.
 *
 * These constants match android.view.View.VISIBLE / INVISIBLE / GONE, so they
 * can be assigned directly to View.visibility. This file is pure JVM so the
 * contract stays unit-testable without Robolectric.
 */
object CardLayout {
    const val VISIBLE = 0
    const val INVISIBLE = 4
    const val GONE = 8

    enum class State { IDLE, QUEUED, RUNNING, DONE }

    data class Slots(
        val badge: Int,
        val progress: Int,
        val runText: Int,
    )

    fun slots(state: State): Slots = when (state) {
        State.IDLE -> Slots(INVISIBLE, INVISIBLE, INVISIBLE)
        State.QUEUED -> Slots(VISIBLE, INVISIBLE, INVISIBLE)
        State.RUNNING -> Slots(VISIBLE, VISIBLE, VISIBLE)
        State.DONE -> Slots(INVISIBLE, INVISIBLE, INVISIBLE)
    }

    /** Number of conditional slots still occupying layout space. Must be 3 for every state. */
    fun occupiedSlotCount(state: State): Int {
        val s = slots(state)
        return listOf(s.badge, s.progress, s.runText)
            .count { it == VISIBLE || it == INVISIBLE }
    }

    /** True when no slot uses GONE and all three slots are reserved. */
    fun isStable(state: State): Boolean {
        val s = slots(state)
        val values = listOf(s.badge, s.progress, s.runText)
        return values.all { it == VISIBLE || it == INVISIBLE } &&
            occupiedSlotCount(state) == 3
    }

    /** Layout fingerprint: "1" = occupies space, "0" = removed. Must be "111" for every state. */
    fun fingerprint(state: State): String {
        val s = slots(state)
        val b = if (s.badge == VISIBLE || s.badge == INVISIBLE) "1" else "0"
        val p = if (s.progress == VISIBLE || s.progress == INVISIBLE) "1" else "0"
        val r = if (s.runText == VISIBLE || s.runText == INVISIBLE) "1" else "0"
        return b + p + r
    }
}
