package com.dsh.photobak.util

import com.dsh.photobak.core.state.RunState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 运行中状态的展示文案（迁移自 v1 `LiveRunTest` 的 text() 用例，逐字等价）。
 *
 * 这些数字直接决定卡片上的进度条与通知文字，算错会表现为"卡在 0% 不动"或"跳到 100% 又回退"。
 */
class RunStateTextTest {

    private fun run(
        index: Int,
        total: Int,
        done: Long = 0L,
        size: Long = 1000L,
        phase: RunState.Phase = RunState.Phase.UPLOAD,
        concurrent: Boolean = false,
    ) = RunState(
        profileId = "p1",
        profileName = "TestAlbum",
        phase = phase,
        index = index,
        total = total,
        fileName = "dji_mimo.mp4",
        bytesDone = done,
        bytesTotal = size,
        fileStartedAt = 1_000L,
        concurrent = concurrent,
    )

    @Test
    fun `扫描 核对 去重阶段分别给出提示文案`() {
        assertEquals("正在扫描备份源…", RunState("p1", "n", RunState.Phase.SCAN).text())
        assertEquals("正在核对远端已有文件…", RunState("p1", "n", RunState.Phase.CHECK).text())
        assertEquals("正在比对跨目录重复文件…", RunState("p1", "n", RunState.Phase.DEDUP).text())
    }

    @Test
    fun `文案带上序号 百分比 文件名与体积`() {
        val text = run(2, 7, done = 3_500_000L, size = 10_000_000L).text()
        assertTrue(text.startsWith("2/7 · 35% · dji_mimo.mp4"))
        assertTrue(text.contains("MB"))
    }

    @Test
    fun `没有字节信息时文案只给序号和文件名`() {
        val text = run(2, 7, done = 0L, size = 0L).text()
        assertEquals("2/7 · dji_mimo.mp4", text)
    }

    @Test
    fun `并行上传按波聚合进度并标注并行`() {
        val wave = run(1, 3, done = 500L, size = 1000L).copy(
            fileName = "并行 2 项：a.jpg、b.jpg",
            concurrent = true,
        )
        assertTrue(wave.text().startsWith("并行 1/3 · 50% · 并行 2 项"))
    }
}
