package com.dsh.photobak.util

import com.dsh.photobak.data.Layout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 增量索引的远端校验。
 *
 * 对应真机问题：`\\MyRouter\sda2\PhotoBackup\TestAlbum` 已清空，
 * 但索引里还有 7 条记录，任务连续几十次都回「无新文件，已是最新状态」。
 */
class RemoteVerifierTest {

    private val zone: ZoneId = ZoneId.systemDefault()

    private fun at(year: Int, month: Int, day: Int): Long =
        LocalDateTime.of(year, month, day, 10, 0).atZone(zone).toInstant().toEpochMilli()

    private fun entry(name: String, modified: Long): RemoteVerifier.Entry =
        RemoteVerifier.Entry(key = "key:$name", remoteName = name, lastModified = modified)

    @Test
    fun `目标目录为空时全部判为缺失`() {
        val entries = listOf(
            entry("IMG_0001.jpg", at(2026, 11, 1)),
            entry("MVI_0002.mp4", at(2026, 11, 1)),
        )
        val result = RemoteVerifier.verify(entries, "PhotoBackup/TestAlbum", Layout.FLAT) {
            DirListing.Found(emptySet())
        }

        assertEquals(2, result.missingCount)
        assertTrue(result.remoteMissing)
        assertEquals(1, result.checkedDirs)
        assertEquals(0, result.unverifiedDirs)
    }

    @Test
    fun `目标目录不存在时也判为缺失`() {
        val entries = listOf(entry("IMG_0001.jpg", at(2026, 11, 1)))
        val result = RemoteVerifier.verify(entries, "PhotoBackup/TestAlbum", Layout.FLAT) {
            DirListing.Missing
        }

        assertEquals(listOf("key:IMG_0001.jpg"), result.missingKeys)
        assertTrue(result.remoteMissing)
    }

    @Test
    fun `分层布局下子目录缺失只影响该目录的记录`() {
        val entries = listOf(
            entry("a.jpg", at(2025, 3, 1)),
            entry("b.jpg", at(2026, 11, 1)),
        )
        val result = RemoteVerifier.verify(entries, "backup", Layout.YEAR_MONTH) { dir ->
            when (dir) {
                "backup/2025/03" -> DirListing.Found(setOf("a.jpg"))
                "backup/2026/11" -> DirListing.Missing
                else -> error("意外的目录 $dir")
            }
        }

        assertEquals(listOf("key:b.jpg"), result.missingKeys)
        // 命中的是子目录，不代表整个目标目录没了
        assertFalse(result.remoteMissing)
        assertEquals(2, result.checkedDirs)
    }

    @Test
    fun `文件都在位时不报缺失`() {
        val entries = listOf(
            entry("IMG_0001.jpg", at(2026, 11, 1)),
            entry("MVI_0002.mp4", at(2026, 11, 1)),
        )
        val result = RemoteVerifier.verify(entries, "backup", Layout.FLAT) {
            DirListing.Found(setOf("IMG_0001.jpg", "MVI_0002.mp4", "extra.jpg"))
        }

        assertEquals(0, result.missingCount)
        assertFalse(result.remoteMissing)
    }

    @Test
    fun `部分被删只重传被删的那几个`() {
        val entries = listOf(
            entry("IMG_0001.jpg", at(2026, 11, 1)),
            entry("IMG_0002.jpg", at(2026, 11, 1)),
            entry("MVI_0003.mp4", at(2026, 11, 1)),
        )
        val result = RemoteVerifier.verify(entries, "backup", Layout.FLAT) {
            DirListing.Found(setOf("IMG_0001.jpg", "MVI_0003.mp4"))
        }

        assertEquals(listOf("key:IMG_0002.jpg"), result.missingKeys)
    }

    @Test
    fun `重命名策略产生的副本算在位`() {
        val entries = listOf(entry("IMG_0001.jpg", at(2026, 11, 1)))
        val result = RemoteVerifier.verify(entries, "backup", Layout.FLAT) {
            DirListing.Found(setOf("IMG_0001 (1).jpg"))
        }

        assertEquals(0, result.missingCount)
    }

    @Test
    fun `名字本身带括号时也能认出重命名副本`() {
        val entries = listOf(entry("IMG (1).jpg", at(2026, 11, 1)))
        val result = RemoteVerifier.verify(entries, "backup", Layout.FLAT) {
            DirListing.Found(setOf("IMG (1) (2).jpg"))
        }

        // withSuffix 会再追加一层后缀，`IMG (1) (2).jpg` 就是这张照片的副本
        assertEquals(0, result.missingCount)
    }

    @Test
    fun `SMB 大小写不敏感`() {
        val entries = listOf(entry("img_0001.JPG", at(2026, 11, 1)))
        val result = RemoteVerifier.verify(entries, "backup", Layout.FLAT) {
            DirListing.Found(setOf("IMG_0001.jpg"))
        }

        assertEquals(0, result.missingCount)
    }

    @Test
    fun `目录读不出来时保守处理不重传`() {
        val entries = listOf(entry("IMG_0001.jpg", at(2026, 11, 1)))
        val result = RemoteVerifier.verify(entries, "backup", Layout.FLAT) {
            DirListing.Unknown
        }

        assertEquals(0, result.missingCount)
        assertEquals(0, result.checkedDirs)
        assertEquals(1, result.unverifiedDirs)
        assertFalse(result.remoteMissing)
    }

    @Test
    fun `没有索引记录时不去查远端`() {
        var called = 0
        val result = RemoteVerifier.verify(emptyList(), "backup", Layout.FLAT) {
            called++
            DirListing.Found(emptySet())
        }

        assertEquals(0, called)
        assertEquals(0, result.missingCount)
    }

    @Test
    fun `同一目录只列一次`() {
        val entries = listOf(
            entry("a.jpg", at(2026, 11, 1)),
            entry("b.jpg", at(2026, 11, 1)),
            entry("c.jpg", at(2026, 11, 1)),
        )
        var calls = 0
        RemoteVerifier.verify(entries, "backup", Layout.FLAT) {
            calls++
            DirListing.Found(setOf("a.jpg", "b.jpg", "c.jpg"))
        }

        assertEquals(1, calls)
    }

    @Test
    fun `目标目录带首尾斜杠不影响归组`() {
        val entries = listOf(entry("a.jpg", at(2026, 11, 1)))
        var seen = ""
        RemoteVerifier.verify(entries, "/backup/", Layout.FLAT) { dir ->
            seen = dir
            DirListing.Found(setOf("a.jpg"))
        }

        assertEquals("backup", seen)
    }

    @Test
    fun `verifyAll 一次交付全部目录且缺项按无法读取处理`() {
        val entries = listOf(
            entry("a.jpg", at(2025, 3, 1)),
            entry("b.jpg", at(2026, 11, 1)),
        )
        val asked = ArrayList<Set<String>>()
        val result = RemoteVerifier.verifyAll(entries, "backup", Layout.YEAR_MONTH) { dirs ->
            asked += dirs
            // 2026/11 没有返回 → 按 Unknown，不能判成缺失（避免抖动触发重复上传）
            mapOf("backup/2025/03" to DirListing.Found(setOf("a.jpg")))
        }

        assertEquals(1, asked.size)
        assertEquals(setOf("backup/2025/03", "backup/2026/11"), asked.single())
        assertEquals(0, result.missingCount)
        assertEquals(1, result.unverifiedDirs)
    }

    @Test
    fun `重命名副本在大量同目录项下仍准确识别`() {
        val names = (1..500).flatMap { listOf("IMG_$it.jpg", "IMG_$it (1).jpg") }.toSet()
        val entries = (1..500).map { entry("IMG_$it.jpg", at(2026, 11, 1)) } +
            listOf(entry("IMG_9999.jpg", at(2026, 11, 1)))
        val result = RemoteVerifier.verify(entries, "backup", Layout.FLAT) {
            DirListing.Found(names)
        }
        assertEquals(listOf("key:IMG_9999.jpg"), result.missingKeys)
    }
}
