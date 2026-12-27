package com.dsh.photobak.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** 回收站路径、重名规避与 30 天过期判定。 */
class RecycleBinTest {

    @Test
    fun `目标路径保留原相对路径并按日期归档`() {
        val target = RecycleBin.targetPath("PhotoBackup/Camera/IMG 001.jpg", "20261227")
        assertEquals(".photobak-recycle/20261227/PhotoBackup/Camera/IMG 001.jpg", target)
    }

    @Test
    fun `前后斜杠与反斜杠会被规范化`() {
        assertEquals(
            ".photobak-recycle/20261227/A/b.jpg",
            RecycleBin.targetPath("/A\\b.jpg/", "20261227")
        )
    }

    @Test
    fun `目标重名时追加序号而不覆盖`() {
        val taken = setOf(".photobak-recycle/20261227/A/IMG.jpg")
        val target = RecycleBin.targetPath("A/IMG.jpg", "20261227") { it in taken }
        assertEquals(".photobak-recycle/20261227/A/IMG-1.jpg", target)

        val taken2 = taken + ".photobak-recycle/20261227/A/IMG-1.jpg"
        assertEquals(
            ".photobak-recycle/20261227/A/IMG-2.jpg",
            RecycleBin.targetPath("A/IMG.jpg", "20261227") { it in taken2 }
        )
    }

    @Test
    fun `无扩展名文件重名追加序号`() {
        val taken = setOf(".photobak-recycle/20261227/A/README")
        val target = RecycleBin.targetPath("A/README", "20261227") { it in taken }
        assertEquals(".photobak-recycle/20261227/A/README-1", target)
    }

    @Test
    fun `超过三十天才算过期`() {
        assertFalse(RecycleBin.isExpired("20261127", "20261227", keepDays = 30))
        assertTrue(RecycleBin.isExpired("20261126", "20261227", keepDays = 30))
        assertFalse(RecycleBin.isExpired("20261227", "20261227"))
        assertTrue(RecycleBin.isExpired("20261101", "20261227"))
    }

    @Test
    fun `非法日期不判过期 避免误删`() {
        assertFalse(RecycleBin.isExpired("not-a-day", "20261227"))
        assertFalse(RecycleBin.isExpired("20261399", "20261227"))
        assertFalse(RecycleBin.isExpired("20261126", "bad"))
    }

    @Test
    fun `自有路径检查只认回收站目录`() {
        assertTrue(RecycleBin.isOwnedPath(".photobak-recycle"))
        assertTrue(RecycleBin.isOwnedPath(".photobak-recycle/20261126"))
        assertTrue(RecycleBin.isOwnedPath("/.photobak-recycle/20261126/A.jpg/"))
        assertFalse(RecycleBin.isOwnedPath("PhotoBackup"))
        assertFalse(RecycleBin.isOwnedPath(".photobak-recycle-old/20261126"))
        assertFalse(RecycleBin.isOwnedPath(""))
    }

    @Test
    fun `日期戳按指定时区生成`() {
        // 2026-12-27 16:30 UTC：UTC+8 已是 12-28 00:30，UTC 仍是 12-27
        val utcMs = java.time.ZonedDateTime.of(2026, 12, 27, 16, 30, 0, 0, java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        assertEquals("20261228", RecycleBin.dayStamp(utcMs, TimeZone.getTimeZone("Asia/Shanghai")))
        assertEquals("20261227", RecycleBin.dayStamp(utcMs, TimeZone.getTimeZone("UTC")))
    }
}
