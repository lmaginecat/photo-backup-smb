package com.dsh.photobak.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 相册聚合：MediaStore 逐条记录 → 相册摘要。
 *
 * 这一层是纯 Kotlin，不碰 ContentResolver，所以能把"相册里到底有多少项"
 * 钉死在断言里。真实事故：TestAlbum 有 4 张图片 + 3 个视频，
 * 选择器却只显示 4 项（视频被备份范围参数挡掉了）。
 */
class AlbumAggregatorTest {

    private fun AlbumAggregator.addPhoto(bucket: Long, id: Long, at: Long, path: String = "DCIM/TestAlbum/") =
        add(bucket, "TestAlbum", path, at, isVideo = false, mediaId = id)

    private fun AlbumAggregator.addVideo(bucket: Long, id: Long, at: Long, path: String = "DCIM/TestAlbum/") =
        add(bucket, "TestAlbum", path, at, isVideo = true, mediaId = id)

    @Test
    fun `图片和视频都计入总数`() {
        val aggregator = AlbumAggregator()
        repeat(4) { aggregator.addPhoto(-1234567890L, id = it + 1L, at = 1_000L + it) }
        repeat(3) { aggregator.addVideo(-1234567890L, id = it + 1L, at = 2_000L + it) }

        val album = aggregator.build().single()
        assertEquals(4, album.imageCount)
        assertEquals(3, album.videoCount)
        assertEquals(7, album.total)
        assertEquals("TestAlbum", album.name)
        assertEquals("DCIM/TestAlbum/", album.relativePath)
    }

    @Test
    fun `只有视频的相册也会出现且封面用视频`() {
        val aggregator = AlbumAggregator()
        aggregator.addVideo(bucket = 42L, id = 7L, at = 5_000L)
        aggregator.addVideo(bucket = 42L, id = 9L, at = 9_000L)

        val album = aggregator.build().single()
        assertEquals(0, album.imageCount)
        assertEquals(2, album.videoCount)
        assertEquals(2, album.total)
        assertTrue(album.coverIsVideo)
        assertEquals(9L, album.coverMediaId) // 最新一条视频
        assertEquals(9_000L, album.latestModified)
    }

    @Test
    fun `封面优先取最新图片而不是最新媒体`() {
        val aggregator = AlbumAggregator()
        aggregator.addPhoto(bucket = 1L, id = 11L, at = 1_000L)
        aggregator.addPhoto(bucket = 1L, id = 12L, at = 3_000L)
        // 视频更新，但视频 URI 解不出位图，封面仍应是较新的那张图片
        aggregator.addVideo(bucket = 1L, id = 13L, at = 9_000L)

        val album = aggregator.build().single()
        assertFalse(album.coverIsVideo)
        assertEquals(12L, album.coverMediaId)
        assertEquals(9_000L, album.latestModified) // 排序时间仍按最新媒体
    }

    @Test
    fun `空聚合器不返回任何相册`() {
        assertNull(AlbumAggregator().build().firstOrNull())
    }

    @Test
    fun `按最近修改时间倒序`() {
        val aggregator = AlbumAggregator()
        aggregator.addPhoto(bucket = 1L, id = 1L, at = 1_000L)
        aggregator.addVideo(bucket = 2L, id = 2L, at = 8_000L)
        aggregator.addPhoto(bucket = 3L, id = 3L, at = 4_000L)

        assertEquals(listOf(2L, 3L, 1L), aggregator.build().map { it.bucketId })
    }

    @Test
    fun `负数 bucketId 不会被丢掉`() {
        val aggregator = AlbumAggregator()
        aggregator.addPhoto(bucket = -1234567890L, id = 1L, at = 1_000L)
        aggregator.addPhoto(bucket = -1755354547L, id = 2L, at = 2_000L)

        assertEquals(2, aggregator.build().size)
    }

    @Test
    fun `同名相册按 bucketId 分开统计`() {
        val aggregator = AlbumAggregator()
        aggregator.addPhoto(bucket = 1L, id = 1L, at = 1_000L, path = "DCIM/Camera/")
        aggregator.addPhoto(bucket = 2L, id = 2L, at = 2_000L, path = "Pictures/Camera/")

        val albums = aggregator.build()
        assertEquals(2, albums.size)
        assertEquals(listOf(1, 1), albums.map { it.total })
        assertEquals(listOf("Pictures/Camera/", "DCIM/Camera/"), albums.map { it.relativePath })
    }

    @Test
    fun `名称为空时回退到路径末段再回退到未命名`() {
        val aggregator = AlbumAggregator()
        aggregator.add(1L, null, "DCIM/Screenshots/", 1_000L, isVideo = false, mediaId = 1L)
        aggregator.add(2L, "  ", "", 2_000L, isVideo = true, mediaId = 2L)

        val byId = aggregator.build().associateBy { it.bucketId }
        assertEquals("Screenshots", byId.getValue(1L).name)
        assertEquals("未命名相册", byId.getValue(2L).name)
    }

    @Test
    fun `后到记录不覆盖已有的相册名与路径`() {
        val aggregator = AlbumAggregator()
        aggregator.add(1L, "Camera", "DCIM/Camera/", 1_000L, isVideo = false, mediaId = 1L)
        aggregator.add(1L, null, "", 2_000L, isVideo = true, mediaId = 2L)

        val album = aggregator.build().single()
        assertEquals("Camera", album.name)
        assertEquals("DCIM/Camera/", album.relativePath)
    }
}
