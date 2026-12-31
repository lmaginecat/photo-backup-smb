package com.dsh.photobak.domain.album

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 相册已备份进度与角标文案。 */
class AlbumProgressTest {

    @Test
    fun `部分已备份时显示已备份 x 除以 y 与角标`() {
        val result = AlbumProgress.compute(
            total = 900,
            keys = listOf("a", "b", "c", "d"),
            backedUpKeys = setOf("a", "b")
        )
        assertEquals(2, result.backedUp)
        assertEquals("已备份 2/900", result.text())
        assertEquals("已备份 2/900", result.badge())
        assertFalse(result.complete)
    }

    @Test
    fun `全部已备份时角标提示全部已备份`() {
        val result = AlbumProgress.compute(3, listOf("a", "b", "c"), setOf("a", "b", "c"))
        assertTrue(result.complete)
        assertEquals("✓ 已全部备份", result.badge())
    }

    @Test
    fun `一项都没备份过时没有角标`() {
        val result = AlbumProgress.compute(5, listOf("a", "b"), emptySet())
        assertEquals(0, result.backedUp)
        assertEquals("", result.badge())
        assertEquals("已备份 0/5", result.text())
    }

    @Test
    fun `已备份数不会超过相册总数`() {
        val result = AlbumProgress.compute(2, listOf("a", "b", "c"), setOf("a", "b", "c"))
        assertEquals(2, result.backedUp)
        assertTrue(result.complete)
    }
}
