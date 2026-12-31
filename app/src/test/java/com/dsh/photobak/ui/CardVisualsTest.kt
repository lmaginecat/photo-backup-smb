package com.dsh.photobak.ui

import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.ui.main.CardVisuals
import com.dsh.photobak.ui.main.MainColors
import com.dsh.photobak.ui.main.stateColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务卡片视觉决策（从 MainActivity.applyLive 抽出的纯函数）。
 *
 * 颜色语义：「进行中」蓝 / 「排队·暂停」橙 / 成功绿 / 失败红 / 中性灰。
 * 文案与 v1.7.1 逐字一致（C2）。
 */
class CardVisualsTest {

    private fun run(
        paused: Boolean = false,
        hasFiles: Boolean = true,
        done: Long = 350L,
        size: Long = 1000L,
    ) = RunState(
        profileId = "p1",
        profileName = "相册",
        phase = if (hasFiles) RunState.Phase.UPLOAD else RunState.Phase.SCAN,
        index = 2,
        total = if (hasFiles) 10 else 0,
        fileName = "a.jpg",
        bytesDone = done,
        bytesTotal = size,
        paused = paused,
    )

    // ---- 没有任务在跑 ----

    @Test
    fun `空闲时未排队卡片可立即执行`() {
        val v = CardVisuals.forNoLive(queued = false)
        assertEquals(CardLayout.State.DONE, v.state)
        assertTrue(v.buttonEnabled)
        assertEquals("立即执行", v.buttonText)
        assertFalse(v.resetMeta)
        assertNull(v.runText)
        assertNull(v.percent)
    }

    @Test
    fun `空闲时排队卡片锁定按钮并显示排队中`() {
        val v = CardVisuals.forNoLive(queued = true)
        assertEquals(CardLayout.State.QUEUED, v.state)
        assertEquals("排队中", v.stateText)
        assertEquals("排队中…", v.buttonText)
        assertFalse(v.buttonEnabled)
        assertEquals(MainColors.QUEUED, v.stateColor)
        assertEquals(MainColors.QUEUED, v.badgeColor)
    }

    // ---- 正在执行 ----

    @Test
    fun `执行中的卡片显示备份中与暂停按钮`() {
        val v = CardVisuals.active(run())
        assertEquals(CardLayout.State.RUNNING, v.state)
        assertEquals("备份中", v.stateText)
        assertEquals("执行中", v.badgeText)
        assertEquals("暂停", v.buttonText)
        assertTrue(v.buttonEnabled)
        assertTrue(v.resetMeta)
        assertEquals(MainColors.RUNNING, v.stateColor)
        assertEquals(MainColors.RUNNING, v.badgeColor)
        // 进度文本里的 35% 是当前文件进度（filePercent），不是总进度
        assertTrue(v.runText!!.startsWith("2/10 · 35% · a.jpg"))
        // 总进度 = ((index-1 + 0.35) * 100) / 10 = 13
        assertEquals(13, v.percent)
        assertEquals(false, v.indeterminate)
    }

    @Test
    fun `暂停中的卡片切到警示态并冻结进度动画`() {
        val v = CardVisuals.active(run(paused = true))
        assertEquals("已暂停", v.stateText)
        assertEquals("已暂停", v.badgeText)
        assertEquals("继续", v.buttonText)
        assertEquals(MainColors.PAUSED, v.stateColor)
        assertEquals(MainColors.PAUSED, v.badgeColor)
        // "冻结"= 关掉不确定动画（indeterminate=false），进度停在原处不再呼吸
        assertEquals(false, v.indeterminate)
        assertEquals(13, v.percent)
    }

    @Test
    fun `没有文件数进度时走不确定动画`() {
        // phase=SCAN（非 UPLOAD）→ hasPercent=false → 不确定动画开
        val v = CardVisuals.active(run(hasFiles = false))
        assertTrue(v.indeterminate == true)
        assertNull(v.percent)
    }

    // ---- 有任务在跑时的其它卡片 ----

    @Test
    fun `排队中的卡片不可点`() {
        val v = CardVisuals.pending()
        assertEquals(CardLayout.State.QUEUED, v.state)
        assertEquals("排队中", v.stateText)
        assertEquals("排队中…", v.buttonText)
        assertFalse(v.buttonEnabled)
        assertTrue(v.resetMeta)
    }

    @Test
    fun `与本轮无关的卡片保持完全可操作`() {
        val v = CardVisuals.idle()
        assertEquals(CardLayout.State.IDLE, v.state)
        assertEquals("立即执行", v.buttonText)
        assertTrue(v.buttonEnabled)
        assertFalse(v.resetMeta)
    }

    // ---- 状态颜色映射 ----

    @Test
    fun `状态颜色按结果分类`() {
        assertEquals(MainColors.GRAY, stateColor(null))
        assertEquals(MainColors.RUNNING, stateColor(BackupStatus.RUNNING))
        assertEquals(MainColors.RED, stateColor(BackupStatus.FAILED))
        assertEquals(MainColors.PARTIAL_ORANGE, stateColor(BackupStatus.PARTIAL))
        assertEquals(MainColors.GREEN, stateColor(BackupStatus.SUCCESS))
    }
}
