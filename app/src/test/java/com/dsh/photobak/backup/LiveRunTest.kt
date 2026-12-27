package com.dsh.photobak.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 运行中状态的百分比与文案。
 *
 * 这些数字直接决定卡片上的进度条，算错会表现为"卡在 0% 不动"或"跳到 100% 又回退"。
 */
class LiveRunTest {

    private fun run(
        index: Int,
        total: Int,
        done: Long = 0L,
        size: Long = 1000L,
        phase: LiveRun.Phase = LiveRun.Phase.UPLOAD,
    ) = LiveRun(
        profileId = "p1",
        profileName = "TestAlbum",
        phase = phase,
        index = index,
        total = total,
        fileName = "dji_mimo.mp4",
        bytesDone = done,
        bytesTotal = size,
        fileStartedAt = 1_000L,
    )

    @Test
    fun `单个大文件按字节推进进度`() {
        assertEquals(0, run(1, 1, done = 0L).percent)
        assertEquals(25, run(1, 1, done = 250L).percent)
        assertEquals(50, run(1, 1, done = 500L).percent)
        assertEquals(100, run(1, 1, done = 1000L).percent)
    }

    @Test
    fun `多项任务把当前文件的字节比例摊进总进度`() {
        // 3 项里的第 2 项，已传一半 → (1 + 0.5) / 3 = 50%
        assertEquals(50, run(2, 3, done = 500L).percent)
        assertEquals(33, run(2, 3, done = 0L).percent)
        assertEquals(100, run(3, 3, done = 1000L).percent)
    }

    @Test
    fun `未知大小时不给出百分比`() {
        val scanning = LiveRun("p1", "TestAlbum", LiveRun.Phase.SCAN)
        assertFalse(scanning.hasPercent)
        assertEquals(0, scanning.percent)
        assertEquals("正在扫描备份源…", scanning.text())

        // 总数未知时进度条应该是"不确定"态，而不是停在 0%
        assertFalse(run(1, 0, done = 10L).hasPercent)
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
    fun `字节比例越界时夹在 0 到 100`() {
        assertEquals(100, run(1, 1, done = 5000L, size = 1000L).filePercent)
        assertEquals(0, run(1, 1, done = -10L, size = 1000L).filePercent)
    }

    @Test
    fun `速率在样本不足时不计算`() {
        assertEquals(0L, run(1, 1, done = 500L).bytesPerSecond(now = 1_200L))
        // 2 秒传了 2 MB → 1 MB/s
        assertEquals(1_048_576L, run(1, 1, done = 2_097_152L).bytesPerSecond(now = 3_000L))
    }

    @Test
    fun `核对远端阶段单独提示`() {
        val checking = LiveRun("p1", "TestAlbum", LiveRun.Phase.CHECK)
        assertEquals("正在核对远端已有文件…", checking.text())
    }

    @Test
    fun `并行上传按波聚合进度并标注并行`() {
        // 第 1 波（3 个文件里的前 2 个并行），已传一半 → (0 + 0.5)/3 = 16%
        val wave = LiveRun(
            profileId = "p1",
            profileName = "TestAlbum",
            phase = LiveRun.Phase.UPLOAD,
            index = 1,
            total = 3,
            fileName = "并行 2 项：a.jpg、b.jpg",
            bytesDone = 500L,
            bytesTotal = 1000L,
            concurrent = true,
        )
        assertEquals(16, wave.percent)
        assertTrue(wave.text().startsWith("并行 1/3 · 50% · 并行 2 项"))
        // 第二波开始时 index=3（前 2 项已完成），与串行公式一致
        assertEquals(83, wave.copy(index = 3, bytesDone = 500L).percent)
    }
}
