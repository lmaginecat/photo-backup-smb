package com.dsh.photobak.ui

import com.dsh.photobak.core.state.RunState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 编辑页顶部横幅的文案。
 *
 * 执行中的任务不再独占界面，但必须让人一眼分清两件事：正在跑的是谁、
 * 我正在改的是谁；以及保存会不会把正在跑的那一轮打断（不会）。
 */
class RunBannerTextTest {

    private fun live(
        id: String = "p1",
        name: String = "相机",
        phase: RunState.Phase = RunState.Phase.UPLOAD,
        index: Int = 3,
        total: Int = 12,
        paused: Boolean = false,
    ) = RunState(
        profileId = id,
        profileName = name,
        phase = phase,
        index = index,
        total = total,
        fileName = "IMG_0001.jpg",
        bytesDone = 10,
        bytesTotal = 100,
        paused = paused,
    )

    @Test
    fun `没有任务在执行时不显示横幅`() {
        assertNull(RunBannerText.of(null, "p1"))
        assertNull(RunBannerText.of(null, null))
    }

    @Test
    fun `编辑的就是执行中的任务 说明不会打断且下次生效`() {
        val banner = RunBannerText.of(live(), editingProfileId = "p1")!!
        assertTrue(banner.title.contains("该任务正在执行中"))
        assertTrue(banner.title.contains("3/12"))
        assertTrue(banner.detail.contains("不会中断"))
        assertTrue(banner.detail.contains("下次执行生效"))
    }

    @Test
    fun `编辑另一个任务时 说明两边互不影响`() {
        val banner = RunBannerText.of(live(name = "相机"), editingProfileId = "p2")!!
        assertTrue(banner.title.contains("「相机」正在执行中"))
        assertTrue(banner.detail.contains("不会影响它"))
    }

    @Test
    fun `新建任务 没有 id 时按另一个任务处理`() {
        val banner = RunBannerText.of(live(), editingProfileId = null)!!
        assertTrue(banner.title.contains("正在执行中"))
        assertTrue(banner.detail.contains("不会影响它"))
    }

    @Test
    fun `扫描阶段不带条目进度`() {
        val banner = RunBannerText.of(
            live(phase = RunState.Phase.SCAN, index = 0, total = 0),
            editingProfileId = "p1",
        )!!
        assertEquals("该任务正在执行中", banner.title)
    }

    @Test
    fun `暂停时横幅标明已暂停并提示如何继续`() {
        val mine = RunBannerText.of(live(paused = true), editingProfileId = "p1")!!
        assertTrue(mine.title.contains("已暂停"))
        assertTrue(mine.title.contains("3/12"))
        assertTrue(mine.detail.contains("继续"))
        assertTrue(mine.detail.contains("下次执行生效"))

        val other = RunBannerText.of(live(paused = true, name = "相机"), editingProfileId = "p2")!!
        assertTrue(other.title.contains("「相机」已暂停"))
        assertTrue(other.detail.contains("继续"))
        assertTrue(other.detail.contains("不会影响它"))
    }
}
