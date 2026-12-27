package com.dsh.photobak.util

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunSelectionTest {

    private fun profile(
        name: String = "任务",
        auto: Boolean = true,
        hasSource: Boolean = true,
    ) = BackupProfile(
        name = name,
        sourceKind = if (hasSource) SourceKind.ALBUM else SourceKind.FOLDER,
        albumId = if (hasSource) 1L else 0L,
        autoEnabled = auto,
    )

    @Test
   fun keepsOnlyValidAndEnabled() {
        val all = listOf(
            profile("有效+开启", auto = true, hasSource = true),
            profile("有效+未开", auto = false, hasSource = true),
            profile("无效+开启", auto = true, hasSource = false),
            profile("无效+未开", auto = false, hasSource = false),
        )
        assertEquals(listOf("有效+开启"), RunSelection.enabled(all).map { it.name })
    }

    @Test
    fun emptyWhenNoEnabledTasks() {
        assertTrue(RunSelection.enabled(listOf(profile(auto = false))).isEmpty())
    }

    @Test
    fun preservesOrderAndAllEnabled() {
        val all = (1..10).map { profile("任务$it", auto = it % 2 == 0, hasSource = true) }
        assertEquals(
            (2..10 step 2).map { "任务$it" },
            RunSelection.enabled(all).map { it.name },
        )
    }

    @Test
    fun blankNameIsInvalid() {
        val blank = profile(name = "  ", auto = true, hasSource = true)
        assertTrue(RunSelection.enabled(listOf(blank)).isEmpty())
    }
}
