package com.dsh.photobak.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 进度转发：150ms 节流、5 秒心跳、波聚合标签与字节求和。 */
class ProgressTrackerTest {

    private val tracker = FakeTracker()
    private val logs = ArrayList<String>()
    private val progress = ArrayList<EngineProgress>()
    private var now = 10_000L

    private fun trackerFor(total: Int, onProgress: Boolean = true) = ProgressTracker(
        total = total,
        tracker = tracker,
        clock = { now },
        onProgress = if (onProgress) { p -> progress += p } else null,
        log = { logs += it },
    )

    @Test
    fun `串行开始写beginFile并发首帧`() {
        val p = trackerFor(5)
        p.serialStart(0, ef("a.jpg", 1000L))
        assertEquals(listOf("1/5|a.jpg|1000"), tracker.beginFiles)
        assertEquals(listOf(EngineProgress(1, 5, "a.jpg", 0L, 1000L)), progress)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `字节推进按150毫秒节流`() {
        val p = trackerFor(5)
        val reporter = p.serialStart(0, ef("a.jpg", 1000L))
        reporter(10L)
        now += 100
        reporter(20L)
        now += 50
        reporter(30L)
        assertEquals(listOf(10L, 30L), tracker.bytesSeen)
        assertEquals(listOf(0L, 10L, 30L), progress.map { it.bytesDone })
    }

    @Test
    fun `每5秒输出心跳日志且百分比与速率口径正确`() {
        val p = trackerFor(1)
        val reporter = p.serialStart(0, ef("a.jpg", 1000L))
        now = 15_000L
        reporter(500L)
        now = 15_100L
        reporter(600L)
        now = 20_000L
        reporter(1000L)
        assertEquals(
            listOf(
                "… 上传中 a.jpg 50%（100 B/s）",
                "… 上传中 a.jpg 100%（100 B/s）",
            ),
            logs,
        )
    }

    @Test
    fun `零字节文件不输出心跳日志`() {
        val p = trackerFor(1)
        val reporter = p.serialStart(0, ef("empty.jpg", 0L))
        now = 20_000L
        reporter(0L)
        assertTrue(logs.isEmpty())
        assertEquals(listOf(0L), tracker.bytesSeen)
    }

    @Test
    fun `百分比上限截断为100`() {
        val p = trackerFor(1)
        val reporter = p.serialStart(0, ef("a.jpg", 1000L))
        now = 15_000L
        reporter(1500L)
        assertEquals(listOf("… 上传中 a.jpg 100%（300 B/s）"), logs)
    }

    @Test
    fun `不传进度回调时仍更新实时状态`() {
        val p = trackerFor(2, onProgress = false)
        val reporter = p.serialStart(0, ef("a.jpg", 500L))
        reporter(100L)
        assertTrue(progress.isEmpty())
        assertEquals(listOf(100L), tracker.bytesSeen)
    }

    @Test
    fun `波聚合进度按字节求和并先发reset帧`() {
        val p = trackerFor(5)
        val wave = listOf(1 to ef("a.jpg", 100L), 2 to ef("b.jpg", 100L), 3 to ef("c.jpg", 100L))
        val waveProgress = p.waveStart(wave)

        assertEquals(
            "2/5|并行 3 项：a.jpg、b.jpg、c.jpg|0/300|reset",
            tracker.parallels.first(),
        )
        assertEquals(EngineProgress(2, 5, "并行 3 项：a.jpg、b.jpg、c.jpg", 0L, 300L), progress.first())

        val ra = waveProgress.reporterFor(wave[0].second)
        val rb = waveProgress.reporterFor(wave[1].second)
        ra(50L)
        rb(70L)
        assertEquals(
            listOf(
                "2/5|并行 3 项：a.jpg、b.jpg、c.jpg|0/300|reset",
                "2/5|并行 3 项：a.jpg、b.jpg、c.jpg|50/300|tick",
                "2/5|并行 3 项：a.jpg、b.jpg、c.jpg|120/300|tick",
            ),
            tracker.parallels,
        )
        assertEquals(listOf(0L, 50L, 120L), progress.map { it.bytesDone })
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `波标签中的文件名截断到18个字`() {
        val p = trackerFor(2)
        val longName = "1234567890123456789012345.jpg"
        val wave = listOf(0 to ef("a.jpg", 10L), 1 to ef(longName, 10L))
        val label = p.waveStart(wave).let { tracker.parallels.first() }
        assertTrue(label.contains("并行 2 项：a.jpg、123456789012345678"))
        assertTrue(!label.contains(longName))
    }

    @Test
    fun `进度文案按字节数与名称拼装`() {
        assertEquals("3/7 · 42%：x.jpg", EngineProgress(3, 7, "x.jpg", 42L, 100L).text())
        assertEquals("3/7：x.jpg", EngineProgress(3, 7, "x.jpg").text())
    }
}
