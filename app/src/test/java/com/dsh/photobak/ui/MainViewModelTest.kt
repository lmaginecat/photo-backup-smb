package com.dsh.photobak.ui

import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.ui.main.MainViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页文案纯函数与跨旋转状态（从 MainActivity 抽出的部分，RK-01）。
 * 文案与 v1.7.1 逐字一致（C2）。
 */
class MainViewModelTest {

    // ---- 执行入口文案 ----

    @Test
    fun `排队提示区分忙碌与空闲`() {
        assertEquals(
            "「旅行照」已加入队列，当前任务结束后开始（不影响正在执行的任务）",
            MainViewModel.queueText("旅行照", busy = true)
        )
        assertEquals(
            "「旅行照」已开始，进度见通知与日志",
            MainViewModel.queueText("旅行照", busy = false)
        )
    }

    @Test
    fun `一键执行提示按数量与忙碌态组合`() {
        assertEquals(
            "「3 个任务」已加入队列，当前任务结束后开始（不影响正在执行的任务）",
            MainViewModel.batchText(3, busy = true)
        )
        assertEquals(
            "已开始执行 3 个任务，进度见通知与日志",
            MainViewModel.batchText(3, busy = false)
        )
    }

    @Test
    fun `重复启动提示按暂停态区分`() {
        assertEquals(
            "「旅行照」已暂停，请先点击任务卡上的「继续」恢复执行",
            MainViewModel.duplicateRunText("旅行照", paused = true)
        )
        assertEquals(
            "「旅行照」正在执行中，无需重复启动",
            MainViewModel.duplicateRunText("旅行照", paused = false)
        )
    }

    // ---- 顶部状态卡 ----

    @Test
    fun `运行中标题区分暂停与执行`() {
        val live = RunState(profileId = "p1", profileName = "旅行照", phase = RunState.Phase.SCAN)
        assertEquals("正在备份：旅行照", MainViewModel.topRunTitle(live))
        assertEquals("已暂停：旅行照", MainViewModel.topRunTitle(live.copy(paused = true)))
    }

    // ---- 跨旋转状态 ----

    @Test
    fun `会话号初始为 -1 保证首次进入也会执行`() {
        val vm = MainViewModel()
        assertEquals(-1, vm.handledSession)
        assertFalse(vm.corruptNotified)
        assertFalse(vm.dedupDialogShowing)
        assertFalse(vm.scanningLan)
        assertTrue(vm.followLogTail)
        assertTrue(vm.handledSession != 0)
    }

    @Test
    fun `会话号可以更新记录`() {
        val vm = MainViewModel()
        vm.handledSession = 7
        assertEquals(7, vm.handledSession)
    }
}
