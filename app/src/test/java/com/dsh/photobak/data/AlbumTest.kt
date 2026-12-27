package com.dsh.photobak.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 相册卡片的数量与第二行文案。
 *
 * 顺序是「总数 → 图片/视频明细 → 路径」，路径放最后：卡片是单行的，
 * 被 ellipsize 截断时先丢掉的是路径，而不是更有用的数量。
 *
 * 回归点：视频必须计入总数。TestAlbum 实测 4 张图片 + 3 个视频，
 * 曾经只显示「4 项」——那是把任务的「含视频」开关错当成了统计口径。
 */
class AlbumTest {

    private fun album(
        imageCount: Int = 10,
        videoCount: Int = 0,
        path: String = "",
    ) = Album(
        bucketId = -1234567890L,
        name = "Camera",
        imageCount = imageCount,
        videoCount = videoCount,
        coverUri = null,
        latestModified = 0L,
        relativePath = path,
    )

    @Test
    fun `总数等于图片数加视频数`() {
        val dji = album(imageCount = 4, videoCount = 3)
        assertEquals(7, dji.count)
        assertTrue(dji.hasVideo)
    }

    @Test
    fun `纯图片相册只显示数量`() {
        val photos = album(imageCount = 4)
        assertEquals("4 项", photos.metaText)
        assertFalse(photos.hasVideo)
    }

    @Test
    fun `含视频时显示图片与视频明细`() {
        assertEquals("7 项 · 4 图 3 视频", album(imageCount = 4, videoCount = 3).metaText)
    }

    @Test
    fun `全部是视频时省略图片明细`() {
        assertEquals("3 项 · 3 视频", album(imageCount = 0, videoCount = 3).metaText)
    }

    @Test
    fun `路径去掉尾部斜杠`() {
        assertEquals(
            "4 项 · DCIM/Camera",
            album(imageCount = 4, path = "DCIM/Camera/").metaText
        )
        assertEquals(
            "7 项 · 4 图 3 视频 · Pictures/Gallery/owner/nothing",
            album(imageCount = 4, videoCount = 3, path = "Pictures/Gallery/owner/nothing/").metaText
        )
    }

    @Test
    fun `存储根目录不留悬空分隔符`() {
        // 根目录下的媒体 relative_path 就是 "/"（adb 截图落在 /sdcard 就是这种），
        // 归一化后为空，第二行不该出现结尾的 " · "
        assertEquals("1 项", album(imageCount = 1, path = "/").metaText)
        assertEquals("2 项 · 2 视频", album(imageCount = 0, videoCount = 2, path = "/").metaText)
    }
}
