package com.dsh.photobak.util

import com.dsh.photobak.domain.dedup.RemoteDedup
import com.dsh.photobak.domain.path.RemotePath

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 去重台账的纯逻辑回归。
 *
 * 背景：跨目录去重删除某副本后，该副本所属任务下一轮会把源文件当"缺失/新文件"
 * 重新上传，去重又删掉另一份，形成 A→B→A 的反复上传循环。台账让被删路径在
 * 「保留副本还在」期间被跳过；这里的每条断言都对应循环能否真正断开。
 */
class DedupLedgerTest {

    private fun entry(
        deleted: String,
        keeper: String,
        size: Long = 1_000L,
        at: Long = 1L,
    ) = DedupLedger.Entry(deleted, keeper, size, at)

    @Test
    fun `记录后被删路径同名同大小命中台账`() {
        val entries = DedupLedger.record(
            entries = emptyList(),
            deletedPath = "Photo/Screenshot/IMG_0001.jpg",
            keeperPath = "Photo/Camera/IMG_0001.jpg",
            size = 1_000L,
            at = 10L,
        )

        val hit = DedupLedger.match(entries, "Photo/Screenshot/IMG_0001.jpg", 1_000L)
        assertNotNull(hit)
        assertEquals("Photo/Camera/IMG_0001.jpg", hit!!.keeperPath)
    }

    @Test
    fun `命中时路径大小写与斜杠归一`() {
        val entries = listOf(entry("Photo/Screenshot/IMG_0001.JPG", "Photo/Camera/IMG_0001.JPG"))
        val hit = DedupLedger.match(entries, "/photo\\screenshot\\img_0001.jpg/", 1_000L)
        assertNotNull(hit)
    }

    @Test
    fun `大小不同不命中`() {
        val entries = listOf(entry("Photo/B/IMG.jpg", "Photo/A/IMG.jpg", size = 1_000L))
        assertNull(DedupLedger.match(entries, "Photo/B/IMG.jpg", 2_000L))
        assertNull(DedupLedger.match(entries, "Photo/B/IMG.jpg", 0L))
    }

    @Test
    fun `其他路径不命中`() {
        val entries = listOf(entry("Photo/B/IMG_1.jpg", "Photo/A/IMG_1.jpg"))
        assertNull(DedupLedger.match(entries, "Photo/B/IMG_2.jpg", 1_000L))
    }

    @Test
    fun `同一被删路径再次记录时替换旧条目而不是叠加`() {
        val first = DedupLedger.record(
            emptyList(), "Photo/B/IMG.jpg", "Photo/A/IMG.jpg", 1_000L, at = 1L
        )
        val second = DedupLedger.record(
            first, "photo/b/img.jpg", "Photo/C/IMG.jpg", 1_000L, at = 2L
        )

        assertEquals(1, second.size)
        val hit = DedupLedger.match(second, "Photo/B/IMG.jpg", 1_000L)!!
        assertEquals("Photo/C/IMG.jpg", hit.keeperPath)
        assertEquals(2L, hit.at)
    }

    /**
     * 多条副本链：B、C 都被删且保留 A；之后 A 又被删、保留 D。
     * 旧条目不能继续指向已经不存在的 A，必须改指新的保留副本 D。
     */
    @Test
    fun `保留副本后来被删时旧条目改指新的保留副本`() {
        var entries = DedupLedger.record(emptyList(), "Photo/B/IMG.jpg", "Photo/A/IMG.jpg", 1_000L, at = 1L)
        entries = DedupLedger.record(entries, "Photo/C/IMG.jpg", "Photo/A/IMG.jpg", 1_000L, at = 2L)
        entries = DedupLedger.record(entries, "Photo/A/IMG.jpg", "Photo/D/IMG.jpg", 1_000L, at = 3L)

        assertEquals("Photo/D/IMG.jpg", DedupLedger.match(entries, "Photo/B/IMG.jpg", 1_000L)!!.keeperPath)
        assertEquals("Photo/D/IMG.jpg", DedupLedger.match(entries, "Photo/C/IMG.jpg", 1_000L)!!.keeperPath)
        assertEquals("Photo/D/IMG.jpg", DedupLedger.match(entries, "Photo/A/IMG.jpg", 1_000L)!!.keeperPath)
        assertEquals(3, entries.size)
    }

    /**
     * B 被删保留 A；之后全量上传把 B 重新传回并反超，去重改为删 A 保留 B。
     * 旧条目 B→A 必须被移除，否则会留下 B→B 这种永远匹配不上的自指记录。
     */
    @Test
    fun `保留副本重新上传反超后旧条目被移除`() {
        val first = DedupLedger.record(
            emptyList(), "Photo/B/IMG.jpg", "Photo/A/IMG.jpg", 1_000L, at = 1L
        )
        val second = DedupLedger.record(
            first, "Photo/A/IMG.jpg", "Photo/B/IMG.jpg", 1_000L, at = 2L
        )

        assertEquals(1, second.size)
        val hit = DedupLedger.match(second, "Photo/A/IMG.jpg", 1_000L)!!
        assertEquals("Photo/B/IMG.jpg", hit.keeperPath)
        assertNull(DedupLedger.match(second, "Photo/B/IMG.jpg", 1_000L))
    }

    @Test
    fun `空白路径或删给自身被忽略`() {
        val base = listOf(entry("Photo/B/IMG.jpg", "Photo/A/IMG.jpg"))
        assertEquals(base, DedupLedger.record(base, " ", "Photo/A/IMG.jpg", 1_000L, at = 2L))
        assertEquals(base, DedupLedger.record(base, "Photo/B/IMG.jpg", "", 1_000L, at = 2L))
        assertEquals(base, DedupLedger.record(base, "photo/b/IMG.jpg", "Photo/B/IMG.jpg", 1_000L, at = 2L))
    }

    @Test
    fun `超过上限时淘汰最旧条目`() {
        var entries = emptyList<DedupLedger.Entry>()
        for (i in 1..5) {
            entries = DedupLedger.record(
                entries,
                deletedPath = "Photo/B/$i.jpg",
                keeperPath = "Photo/A/$i.jpg",
                size = 1_000L,
                at = i.toLong(),
                limit = 2,
            )
        }

        assertEquals(2, entries.size)
        assertEquals(listOf("Photo/B/5.jpg", "Photo/B/4.jpg"), entries.map { it.deletedPath })
    }

    @Test
    fun `without 按被删路径移除且大小写不敏感`() {
        val entries = listOf(
            entry("Photo/B/1.jpg", "Photo/A/1.jpg", at = 2L),
            entry("Photo/B/2.jpg", "Photo/A/2.jpg", at = 1L),
        )
        val left = DedupLedger.without(entries, listOf("/photo/b/1.JPG"))

        assertEquals(1, left.size)
        assertEquals("Photo/B/2.jpg", left.single().deletedPath)
        assertTrue(DedupLedger.without(entries, emptyList()) === entries)
    }

    @Test
    fun `inspect 保留副本存在则跳过、不存在则撤销`() {
        val candidates = listOf(
            "k1" to entry("Photo/B/1.jpg", "Photo/A/1.jpg"),
            "k2" to entry("Photo/B/2.jpg", "Photo/A/2.jpg"),
        )
        val verdicts = DedupLedger.inspect(candidates) { it.deletedPath.endsWith("1.jpg") }

        assertEquals(DedupLedger.Verdict.KeepSkipped("k1"), verdicts[0])
        assertEquals(DedupLedger.Verdict.Revoke("Photo/B/2.jpg"), verdicts[1])
    }

    /**
     * 服务器不可达时逐条探测会每条都等一次超时；第一条失败后其余直接标未确认。
     * 调用方必须据此按失败处理，不能把「全部跳过」误报成「无新文件」成功。
     */
    @Test
    fun `inspect 探测异常时标记未确认且不再继续探测`() {
        val candidates = listOf(
            "k1" to entry("Photo/B/1.jpg", "Photo/A/1.jpg"),
            "k2" to entry("Photo/B/2.jpg", "Photo/A/2.jpg"),
            "k3" to entry("Photo/B/3.jpg", "Photo/A/3.jpg"),
        )
        var calls = 0
        val verdicts = DedupLedger.inspect(candidates) {
            calls++
            throw java.io.IOException("连接超时")
        }

        assertEquals(1, calls)
        assertEquals(3, verdicts.size)
        assertTrue(verdicts.all { it is DedupLedger.Verdict.Unverified })
        val first = verdicts[0] as DedupLedger.Verdict.Unverified
        val third = verdicts[2] as DedupLedger.Verdict.Unverified
        assertEquals("Photo/B/1.jpg", first.deletedPath)
        assertTrue(first.reason.contains("IOException"))
        assertEquals("Photo/B/3.jpg", third.deletedPath)
        assertTrue(third.reason.contains("连接超时"))
    }

    @Test
    fun `recordAll 批量应用与逐条记录等价`() {
        val deletes = listOf(
            DedupLedger.Delete("Photo/B/1.jpg", "Photo/A/1.jpg", 100L, at = 1L),
            DedupLedger.Delete("Photo/A/1.jpg", "Photo/D/1.jpg", 100L, at = 2L),
        )
        val batched = DedupLedger.recordAll(emptyList(), deletes)
        var step = emptyList<DedupLedger.Entry>()
        for (delete in deletes) {
            step = DedupLedger.record(step, delete.deletedPath, delete.keeperPath, delete.size, delete.at)
        }

        assertEquals(step, batched)
        // 旧条目 B→A 的保留副本 A 又被删、保留 D：旧条目必须一起改指 D
        assertEquals("Photo/D/1.jpg", DedupLedger.match(batched, "Photo/B/1.jpg", 100L)!!.keeperPath)
        assertEquals("Photo/D/1.jpg", DedupLedger.match(batched, "Photo/A/1.jpg", 100L)!!.keeperPath)
        assertTrue(DedupLedger.recordAll(emptyList(), emptyList()).isEmpty())
    }

    /**
     * 回归：上传返回的 remotePath 已含任务目标目录；之前再拼一次 remoteDir
     * 会变成 `B/B/...`，导致 dedupRemote 里的 justUploaded 保护永远不命中。
     */
    @Test
    fun `刚上传路径归一化后能命中去重计划，重复拼任务目录则命中不了`() {
        val uploaded = "PhotoBakDedupTest/B/dedup_a.jpg"
        val plan = RemoteDedup.plan(
            files = listOf(
                RemoteDedup.Entry("PhotoBakDedupTest/A/dedup_a.jpg", 8194L, createdAt = 100L),
                RemoteDedup.Entry(uploaded, 8194L, createdAt = 0L, modifiedAt = 50L),
            ),
            preferDir = "PhotoBakDedupTest/B",
        )

        assertEquals(uploaded, plan.deletes.single().path)
        assertTrue(plan.deletes.any { DedupLedger.normalize(it.path) == DedupLedger.normalize(uploaded) })
        val doubled = DedupLedger.normalize(RemotePath.join("PhotoBakDedupTest/B", uploaded))
        assertFalse(plan.deletes.any { DedupLedger.normalize(it.path) == doubled })
    }

    /** Matcher 是 match 的索引版：结果必须逐条一致，否则「是否跳过」会悄悄变。 */
    @Test
    fun `Matcher 与逐条 match 结果一致且同键取第一条`() {
        val entries = listOf(
            entry("Photo\\Camera\\A.jpg", "Photo/Screenshot/A.jpg", 100L, at = 1L),
            entry("photo/camera/a.jpg", "Photo/Other/A.jpg", 100L, at = 2L), // 归一化后同键
            entry("Photo/Camera/B.jpg", "Photo/Screenshot/B.jpg", 200L, at = 3L),
        )
        val matcher = DedupLedger.Matcher.of(entries)

        val queries = listOf(
            Triple("Photo/Camera/A.jpg", 100L, true),
            Triple("Photo/Camera/B.jpg", 200L, true),
            Triple("Photo/Camera/B.jpg", 201L, false),
            Triple("Photo/Camera/C.jpg", 100L, false),
            Triple("Photo/Camera/A.jpg", 0L, false),
            Triple("  ", 100L, false),
        )
        for ((path, size, hit) in queries) {
            val expected = DedupLedger.match(entries, path, size)
            val actual = matcher.match(path, size)
            assertEquals(hit, actual != null)
            assertEquals(expected, actual)
        }
        // 同键保留第一条（与 firstOrNull 语义一致）
        assertEquals("Photo/Screenshot/A.jpg", matcher.match("photo/camera/a.jpg", 100L)!!.keeperPath)
    }

    @Test
    fun `Matcher 建索引后查询不受条目规模影响`() {
        val entries = (1..5_000).map {
            entry("Photo/Camera/img_$it.jpg", "Photo/Screenshot/img_$it.jpg", size = 1_000L + it, at = it.toLong())
        }
        val matcher = DedupLedger.Matcher.of(entries)
        for (i in 1..2_000) {
            val hit = matcher.match("Photo/Camera/img_$i.jpg", 1_000L + i)
            assertNotNull(hit)
            assertEquals("Photo/Screenshot/img_$i.jpg", hit!!.keeperPath)
        }
        assertNull(matcher.match("Photo/Camera/img_9999.jpg", 9_999L))
    }
}
