package com.dsh.photobak.domain.dedup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨目录去重的判定规则。
 *
 * 这里的每一条都对应一次"删错就找不回来"的风险，所以比较方向必须钉死：
 * 保留**最近添加**的那份，而不是最近修改（本 App 上传时会把远端 mtime 回写成
 * 拍摄时间，用它判断新旧会得出完全相反的结论）。
 */
class RemoteDedupTest {

    private fun file(
        path: String,
        size: Long = 1_000L,
        created: Long = 0L,
        modified: Long = 0L,
    ): RemoteDedup.Entry = RemoteDedup.Entry(path, size, created, modified)

    @Test
    fun `跨目录同名同大小删除较旧的一份`() {
        val plan = RemoteDedup.plan(
            files = listOf(
                file("root/Camera/IMG_0001.jpg", created = 1_000L),
                file("root/Screenshot/IMG_0001.jpg", created = 9_000L),
            ),
            preferDir = "root/Camera",
        )

        assertEquals(1, plan.count)
        assertEquals("root/Camera/IMG_0001.jpg", plan.deletes.single().path)
        assertEquals("root/Screenshot/IMG_0001.jpg", plan.deletes.single().keeperPath)
    }

    /**
     * 关键回归：上传后 mtime 被回写成拍摄时间，两份副本的 mtime 往往完全相同甚至
     * 倒挂；只看修改时间会把老副本当成新的留下。
     */
    @Test
    fun `创建时间优先于修改时间`() {
        val plan = RemoteDedup.plan(
            files = listOf(
                file("root/A/IMG_1.jpg", created = 1_000L, modified = 9_999_999L),
                file("root/B/IMG_1.jpg", created = 5_000L, modified = 1_000L),
            ),
            preferDir = "root/A",
        )

        assertEquals("root/A/IMG_1.jpg", plan.deletes.single().path)
        assertEquals("root/B/IMG_1.jpg", plan.deletes.single().keeperPath)
    }

    @Test
    fun `没有创建时间时退回修改时间`() {
        val plan = RemoteDedup.plan(
            files = listOf(
                file("root/A/IMG_2.jpg", modified = 2_000L),
                file("root/B/IMG_2.jpg", modified = 7_000L),
            ),
            preferDir = "root/A",
        )

        assertEquals("root/A/IMG_2.jpg", plan.deletes.single().path)
    }

    @Test
    fun `时间完全打平时优先保留本任务目录`() {
        val plan = RemoteDedup.plan(
            files = listOf(
                file("root/Screenshot/IMG_3.jpg", modified = 5_000L),
                file("root/Camera/IMG_3.jpg", modified = 5_000L),
            ),
            preferDir = "root/Camera",
        )

        assertEquals(1, plan.count)
        assertEquals("root/Screenshot/IMG_3.jpg", plan.deletes.single().path)
        assertEquals("root/Camera/IMG_3.jpg", plan.deletes.single().keeperPath)
    }

    @Test
    fun `大小不同不算同一份`() {
        val plan = RemoteDedup.plan(
            files = listOf(
                file("root/A/IMG_4.jpg", size = 1_000L, created = 1_000L),
                file("root/B/IMG_4.jpg", size = 2_000L, created = 2_000L),
            ),
            preferDir = "root/A",
        )

        assertEquals(0, plan.count)
        assertEquals(0, plan.groups)
    }

    /** 同一目录里同名同大小本不该出现；真出现了也一律不动，避免大小写等边缘问题误删。 */
    @Test
    fun `同一目录内不做删除`() {
        val plan = RemoteDedup.plan(
            files = listOf(
                file("root/A/IMG_5.jpg", created = 1_000L),
                file("root/A/IMG_5.jpg", created = 2_000L),
            ),
            preferDir = "root/A",
        )

        assertEquals(0, plan.count)
    }

    @Test
    fun `非媒体文件与空文件不参与`() {
        val plan = RemoteDedup.plan(
            files = listOf(
                file("root/A/.nomedia", size = 0L),
                file("root/B/.nomedia", size = 0L),
                file("root/A/settings.json", size = 512L),
                file("root/B/settings.json", size = 512L),
                file("root/A/Thumbs.db", size = 0L),
                file("root/B/Thumbs.db", size = 0L),
            ),
            preferDir = "root/A",
        )

        assertEquals(0, plan.count)
        assertEquals(0, plan.files)
    }

    @Test
    fun `三份副本删两份留最新`() {
        val plan = RemoteDedup.plan(
            files = listOf(
                file("root/A/MVI_9.mp4", created = 1_000L),
                file("root/B/MVI_9.mp4", created = 2_000L),
                file("root/C/MVI_9.mp4", created = 3_000L),
            ),
            preferDir = "root/A",
        )

        assertEquals(1, plan.groups)
        assertEquals(2, plan.count)
        assertEquals(
            listOf("root/A/MVI_9.mp4", "root/B/MVI_9.mp4"),
            plan.deletes.map { it.path },
        )
        assertTrue(plan.deletes.all { it.keeperPath == "root/C/MVI_9.mp4" })
    }

    @Test
    fun `文件名大小写不同视为同一份`() {
        val plan = RemoteDedup.plan(
            files = listOf(
                file("root/A/img_0006.JPG", created = 1_000L),
                file("root/B/IMG_0006.jpg", created = 2_000L),
            ),
            preferDir = "root/A",
        )

        assertEquals(1, plan.count)
        assertEquals("root/A/img_0006.JPG", plan.deletes.single().path)
    }

    @Test
    fun `超过单轮上限时截断并标记`() {
        val files = (1..5).flatMap { index ->
            listOf(
                file("root/A/IMG_$index.jpg", created = 1_000L),
                file("root/B/IMG_$index.jpg", created = 2_000L),
            )
        }
        val plan = RemoteDedup.plan(files, preferDir = "root/A", limit = 3)

        assertEquals(5, plan.groups)
        assertEquals(3, plan.deletes.size)
        assertTrue(plan.truncated)
    }

    @Test
    fun `计划可重复且稳定`() {
        val files = listOf(
            file("root/A/IMG_7.jpg", modified = 5_000L),
            file("root/B/IMG_7.jpg", modified = 5_000L),
            file("root/C/IMG_7.jpg", modified = 5_000L),
        )
        val first = RemoteDedup.plan(files, preferDir = "root/B")
        val second = RemoteDedup.plan(files.reversed(), preferDir = "root/B")

        assertEquals(first.deletes.map { it.path }, second.deletes.map { it.path })
        assertTrue(first.deletes.none { it.path == "root/B/IMG_7.jpg" })
    }

    @Test
    fun `目标目录的上一级`() {
        assertEquals("PhotoBackup", RemoteDedup.parentOf("PhotoBackup/TestAlbum"))
        assertEquals("a/b", RemoteDedup.parentOf("/a/b/c/"))
        assertEquals("", RemoteDedup.parentOf("TestAlbum"))
        assertEquals("", RemoteDedup.parentOf(""))
        assertEquals("", RemoteDedup.parentOf("/"))
    }

    @Test
    fun `媒体扩展名判定`() {
        assertTrue(RemoteDedup.isMedia("IMG_0001.JPG"))
        assertTrue(RemoteDedup.isMedia("clip.mov"))
        assertTrue(RemoteDedup.isMedia("photo.heic"))
        assertFalse(RemoteDedup.isMedia(".nomedia"))
        assertFalse(RemoteDedup.isMedia("notes.txt"))
        assertFalse(RemoteDedup.isMedia("noext"))
    }
}
