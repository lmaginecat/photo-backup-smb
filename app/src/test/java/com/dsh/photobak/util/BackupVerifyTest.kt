package com.dsh.photobak.util

import com.dsh.photobak.data.Layout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「校验备份」的快速/完整校验逻辑：只补不删。 */
class BackupVerifyTest {

    private fun target(
        name: String,
        size: Long = 100L,
        modified: Long = 0L,
        hash: String? = "aa",
    ) = BackupVerify.Target("key-$name", name, size, modified, hash)

    @Test
    fun `快速校验按目录批量比对名称与大小`() {
        val targets = listOf(target("a.jpg", 100), target("b.jpg", 200), target("c.jpg", 300))
        val report = BackupVerify.fast(
            targets, "backup", Layout.YEAR,
            listDir = {
                BackupVerify.DirSizes.Found(mapOf("a.jpg" to 100L, "b.jpg" to 999L))
            }
        )
        assertEquals(1, report.ok)
        assertEquals(1, report.count(BackupVerify.ProblemKind.SIZE_MISMATCH))
        assertEquals(1, report.count(BackupVerify.ProblemKind.MISSING))
        assertEquals(2, report.needsReupload.size)
        assertTrue(report.summary().contains("共 3 项"))
        assertTrue(report.summary().contains("远端缺失 1"))
        assertTrue(report.summary().contains("大小不符 1"))
    }

    @Test
    fun `重命名策略生成的名称也算命中`() {
        val targets = listOf(target("IMG_0001.jpg", 100))
        val report = BackupVerify.fast(
            targets, "", Layout.FLAT,
            listDir = { BackupVerify.DirSizes.Found(mapOf("img_0001 (2).jpg" to 100L)) }
        )
        assertEquals(1, report.ok)
        assertTrue(report.problems.isEmpty())
    }

    @Test
    fun `目录不存在与无法读取分别归类`() {
        val missing = BackupVerify.fast(
            listOf(target("a.jpg")), "", Layout.FLAT,
            listDir = { BackupVerify.DirSizes.Missing }
        )
        assertEquals(BackupVerify.ProblemKind.MISSING, missing.problems.single().kind)

        val unknown = BackupVerify.fast(
            listOf(target("a.jpg")), "", Layout.FLAT,
            listDir = { BackupVerify.DirSizes.Unknown }
        )
        assertEquals(BackupVerify.ProblemKind.UNVERIFIED, unknown.problems.single().kind)
        // 无法读取不算需要补传，避免网络抖动触发重复上传
        assertTrue(unknown.needsReupload.isEmpty())
    }

    @Test
    fun `完整校验比对 SHA-256 并区分缺哈希`() {
        val targets = listOf(
            target("ok.jpg", size = 10, hash = "deadbeef"),
            target("bad.jpg", size = 10, hash = "aaaa"),
            target("legacy.jpg", size = 10, hash = null),
            target("gone.jpg", size = 10, hash = "bbbb"),
        )
        val report = BackupVerify.full(
            targets, "dir", Layout.FLAT,
            read = { path ->
                when {
                    path.endsWith("ok.jpg") -> BackupVerify.ReadBack.Ok(10, "DEADBEEF")
                    path.endsWith("bad.jpg") -> BackupVerify.ReadBack.Ok(10, "cccc")
                    path.endsWith("legacy.jpg") -> BackupVerify.ReadBack.Ok(10, "dddd")
                    else -> BackupVerify.ReadBack.Missing
                }
            }
        )
        assertEquals(1, report.ok)
        assertEquals(listOf(BackupVerify.ProblemKind.HASH_MISMATCH, BackupVerify.ProblemKind.NO_HASH, BackupVerify.ProblemKind.MISSING),
            report.problems.map { it.kind })
        assertEquals(2, report.needsReupload.size)
        assertEquals(1, report.count(BackupVerify.ProblemKind.NO_HASH))
        assertTrue(report.summary().contains("缺哈希 1"))
    }

    @Test
    fun `完整校验先比大小再比哈希 大小不符不再报内容不符`() {
        val report = BackupVerify.full(
            listOf(target("x.jpg", size = 100, hash = "aa")), "", Layout.FLAT,
            read = { BackupVerify.ReadBack.Ok(90, "bb") }
        )
        assertEquals(BackupVerify.ProblemKind.SIZE_MISMATCH, report.problems.single().kind)
    }

    @Test
    fun `读取失败归为无法读取且不触发补传`() {
        val report = BackupVerify.full(
            listOf(target("x.jpg")), "", Layout.FLAT,
            read = { BackupVerify.ReadBack.Failed("拒绝访问") }
        )
        assertEquals(BackupVerify.ProblemKind.UNVERIFIED, report.problems.single().kind)
        assertTrue(report.needsReupload.isEmpty())
    }

    @Test
    fun `没有任何项时返回空报告`() {
        val report = BackupVerify.fast(emptyList(), "", Layout.FLAT, { BackupVerify.DirSizes.Missing })
        assertEquals(0, report.total)
        assertTrue(report.problems.isEmpty())
        assertEquals("未发现异常。", report.detailText())
        assertFalse(report.summary().contains("通过 1"))
    }
}
