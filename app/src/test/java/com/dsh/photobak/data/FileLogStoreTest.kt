package com.dsh.photobak.data

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

/** FileLogStore：按批次保留、历史不可读降级、损坏重建与批次查询。 */
class FileLogStoreTest {

    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "photobak-filelog-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
        file = File(dir, "file-log.json")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun log(
        batchId: String,
        name: String,
        at: Long,
        action: FileAction = FileAction.UPLOADED,
        message: String = "",
    ) = FileLog(
        batchId = batchId,
        profileId = "p1",
        name = name,
        remotePath = "PhotoBackup/$name",
        size = 1_000L,
        action = action,
        message = message,
        at = at,
    )

    private fun store(historyIds: () -> Set<String>): FileLogStore =
        FileLogStore(file, historyIdsProvider = historyIds)

    @Test
    fun `appendAll 按时间倒序写盘 可按批次读取`() {
        val s = store { setOf("b1", "b2") }
        s.appendAll(listOf(log("b1", "a.jpg", 3_000L), log("b1", "b.jpg", 1_000L), log("b2", "c.jpg", 2_000L)))

        assertEquals(listOf("b.jpg", "a.jpg"), store { setOf("b1", "b2") }.forBatch("b1").map { it.name })
        assertEquals(2, store { setOf("b1", "b2") }.countForBatch("b1"))
        assertEquals(1, store { setOf("b1", "b2") }.countForBatch("b2"))

        val root = JSONObject(file.readText())
        assertEquals(1, root.getInt("version"))
        assertEquals(1, root.getInt("schemaVersion"))
        val entries = root.getJSONArray("entries")
        assertEquals(3, entries.length())
        assertEquals("a.jpg", entries.getJSONObject(0).getString("name"))
        assertEquals("c.jpg", entries.getJSONObject(1).getString("name"))
        assertEquals("b.jpg", entries.getJSONObject(2).getString("name"))
    }

    @Test
    fun `孤儿批次写入时被裁剪 当前批次与有效批次保留`() {
        store { setOf("old", "gone", "cur") }
            .appendAll(listOf(log("old", "old.jpg", 1_000L), log("gone", "gone.jpg", 2_000L), log("cur", "cur.jpg", 3_000L)))

        // 第二轮历史里只剩 old：gone / cur 变成孤儿被裁；本批 new 并入保留
        val s = store { setOf("old") }
        s.appendAll(listOf(log("new", "new.jpg", 4_000L)))

        val reloaded = store { setOf("old") }
        assertEquals(1, reloaded.countForBatch("old"))
        assertEquals(1, reloaded.countForBatch("new"))
        assertEquals(0, reloaded.countForBatch("gone"))
        assertEquals(0, reloaded.countForBatch("cur"))
        assertEquals(1, reloaded.countForBatch("new"))
    }

    @Test
    fun `历史不可读时跳过裁剪 全部保留`() {
        val s = store { throw IllegalStateException("history unreadable") }
        s.appendAll(listOf(log("b1", "x.jpg", 1_000L), log("b2", "y.jpg", 2_000L)))

        val reloaded = store { setOf() }
        assertEquals(1, reloaded.countForBatch("b1"))
        assertEquals(1, reloaded.countForBatch("b2"))
    }

    @Test
    fun `损坏文件 appendAll 保留现场并从本批重建`() {
        file.writeText("{not json")
        val s = store { setOf("b1") }
        s.appendAll(listOf(log("b1", "new.jpg", 1_000L)))

        assertEquals(listOf("new.jpg"), store { setOf("b1") }.forBatch("b1").map { it.name })
        assertEquals("{not json", File(dir, "file-log.json.corrupt").readText())
        assertEquals(1, JSONObject(file.readText()).getJSONArray("entries").length())
    }

    @Test
    fun `损坏文件读取路径抛 CorruptDataException 不按空明细处理`() {
        file.writeText("{broken log")
        val s = store { setOf("b1") }
        try {
            s.forBatch("b1")
            fail("损坏明细读取必须抛 CorruptDataException")
        } catch (e: CorruptDataException) {
            // expected
        }
        try {
            s.countForBatch("b1")
            fail("损坏明细计数必须抛 CorruptDataException")
        } catch (e: CorruptDataException) {
            // expected
        }
        assertEquals("{broken log", file.readText())
    }

    @Test
    fun `clear 删除文件 空批次与空列表不写盘`() {
        val s = store { setOf("b1") }
        s.appendAll(emptyList())
        assertFalse(file.exists())

        s.appendAll(listOf(log("b1", "a.jpg", 1_000L)))
        assertTrue(file.exists())
        s.clear()
        assertFalse(file.exists())
        assertTrue(s.forBatch(" ").isEmpty())
        assertTrue(s.forBatch("b1").isEmpty())
        assertEquals(0, s.countForBatch("b1"))
    }
}
