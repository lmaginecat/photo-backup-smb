package com.dsh.photobak.data

import com.dsh.photobak.util.DedupLedger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * 去重台账持久化（完全断掉"删除↔重传"循环需要它能跨进程重启保留）。
 */
class DedupStoreTest {

    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "photobak-dedup-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
        file = File(dir, "dedup-ledger.json")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun `记录后新实例仍能读到并命中`() {
        DedupStore(file).recordDelete("Photo/Screenshot/IMG.jpg", "Photo/Camera/IMG.jpg", 1_000L, at = 88L)

        val entries = DedupStore(file).list()
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("Photo/Screenshot/IMG.jpg", entry.deletedPath)
        assertEquals("Photo/Camera/IMG.jpg", entry.keeperPath)
        assertEquals(1_000L, entry.size)
        assertEquals(88L, entry.at)
        assertFalse(File(dir, "dedup-ledger.json.tmp").exists())
    }

    @Test
    fun `remove 移除指定条目`() {
        val store = DedupStore(file)
        store.recordDelete("Photo/B/1.jpg", "Photo/A/1.jpg", 100L, at = 1L)
        store.recordDelete("Photo/B/2.jpg", "Photo/A/2.jpg", 200L, at = 2L)

        store.remove(listOf("/photo/b/1.jpg"))

        val left = DedupStore(file).list()
        assertEquals(1, left.size)
        assertEquals("Photo/B/2.jpg", left.single().deletedPath)
    }

    @Test
    fun `remove 空集合不写盘`() {
        val store = DedupStore(file)
        store.recordDelete("Photo/B/1.jpg", "Photo/A/1.jpg", 100L, at = 1L)
        val before = file.readText()

        store.remove(emptyList())

        assertEquals(before, file.readText())
    }

    @Test
    fun `recordDeletes 空集合不建文件`() {
        val store = DedupStore(file)

        store.recordDeletes(emptyList())

        assertFalse(file.exists())
    }

    @Test
    fun `recordDeletes 整批写入并保留全部条目`() {
        val store = DedupStore(file)

        store.recordDeletes(
            listOf(
                DedupLedger.Delete("Photo/B/1.jpg", "Photo/A/1.jpg", 100L, at = 1L),
                DedupLedger.Delete("Photo/B/2.jpg", "Photo/A/2.jpg", 200L, at = 2L),
                DedupLedger.Delete("Photo/C/1.jpg", "Photo/A/1.jpg", 100L, at = 3L),
            )
        )

        val entries = DedupStore(file).list()
        assertEquals(3, entries.size)
        assertTrue(entries.any { it.deletedPath == "Photo/B/1.jpg" && it.keeperPath == "Photo/A/1.jpg" })
        assertTrue(entries.any { it.deletedPath == "Photo/C/1.jpg" && it.keeperPath == "Photo/A/1.jpg" })
        assertFalse(File(dir, "dedup-ledger.json.tmp").exists())
    }

    @Test
    fun `台账损坏时按空返回并保留现场，之后可继续写入`() {
        file.writeText("{not json")
        val store = DedupStore(file)

        assertTrue(store.list().isEmpty())
        assertEquals("{not json", file.readText())
        assertTrue(File(dir, "dedup-ledger.json.corrupt").exists())

        // 派生数据：损坏不阻断后续写入，新记录照常生效
        store.recordDelete("Photo/B/IMG.jpg", "Photo/A/IMG.jpg", 100L, at = 5L)
        val hit = store.list().singleOrNull()
        assertEquals("Photo/B/IMG.jpg", hit?.deletedPath)
        assertNull(store.list().firstOrNull { it.deletedPath == "other" })
    }
}
