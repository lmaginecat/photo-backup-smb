package com.dsh.photobak.data

import com.dsh.photobak.data.codec.HistoryCodec
import org.json.JSONArray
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

/** HistoryStore：排序、按 id 更新、120 天裁剪、实例缓存与损坏保护。 */
class HistoryStoreTest {

    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "photobak-history-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
        file = File(dir, "history.json")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun record(
        id: String,
        startedAt: Long = System.currentTimeMillis(),
        status: BackupStatus = BackupStatus.SUCCESS,
        uploaded: Int = 1,
    ) = BackupRecord(
        id = id,
        profileId = "p1",
        profileName = "相机",
        sourceLabel = "相册 · Camera",
        targetPath = "//nas/photo/PhotoBackup/Camera",
        trigger = "手动",
        startedAt = startedAt,
        finishedAt = startedAt + 1_000L,
        status = status,
        uploaded = uploaded,
        scanned = uploaded,
    )

    @Test
    fun `add 后 list 按开始时间倒序且新实例可读`() {
        val now = System.currentTimeMillis()
        val store = HistoryStore(file)
        store.add(record("a", now - 3_000L))
        store.add(record("b", now - 1_000L))
        store.add(record("c", now - 2_000L))

        assertEquals(listOf("b", "c", "a"), HistoryStore(file).list().map { it.id })
        assertEquals("b", store.latest()?.id)
    }

    @Test
    fun `update 按 id 原地更新 找不到则追加`() {
        val now = System.currentTimeMillis()
        val store = HistoryStore(file)
        store.add(record("a", now, BackupStatus.RUNNING, 0))
        store.update(record("a", now, BackupStatus.SUCCESS, 5))

        val afterUpdate = HistoryStore(file).list()
        assertEquals(1, afterUpdate.size)
        assertEquals(BackupStatus.SUCCESS, afterUpdate.single().status)
        assertEquals(5, afterUpdate.single().uploaded)

        store.update(record("b", now - 1_000L))
        assertEquals(setOf("a", "b"), HistoryStore(file).list().map { it.id }.toSet())
    }

    @Test
    fun `读取时裁剪超过 120 天的记录`() {
        val now = System.currentTimeMillis()
        val day = 24 * 60 * 60 * 1000L
        val root = JSONObject().put("version", 1).put(
            "records",
            JSONArray().apply {
                put(HistoryCodec.encodeRecord(record("expired", now - 121 * day)))
                put(HistoryCodec.encodeRecord(record("fresh", now - day)))
            },
        )
        file.writeText(root.toString())

        assertEquals(listOf("fresh"), HistoryStore(file).list().map { it.id })
    }

    @Test
    fun `写入时也裁剪超过 120 天的记录`() {
        val now = System.currentTimeMillis()
        val day = 24 * 60 * 60 * 1000L
        val store = HistoryStore(file)
        store.add(record("fresh", now - day))
        store.add(record("expired", now - 121 * day))

        val records = JSONObject(file.readText()).getJSONArray("records")
        assertEquals(1, records.length())
        assertEquals("fresh", records.getJSONObject(0).getString("id"))
    }

    @Test
    fun `写盘结构含 version 与 schemaVersion 并按时间倒序`() {
        val now = System.currentTimeMillis()
        val store = HistoryStore(file)
        store.add(record("older", now - 5_000L))
        store.add(record("newer", now))

        val root = JSONObject(file.readText())
        assertEquals(1, root.getInt("version"))
        assertEquals(1, root.getInt("schemaVersion"))
        val records = root.getJSONArray("records")
        assertEquals("newer", records.getJSONObject(0).getString("id"))
        assertEquals("older", records.getJSONObject(1).getString("id"))
    }

    @Test
    fun `缓存按文件签名失效 另一实例写入后本实例可见`() {
        val now = System.currentTimeMillis()
        val reader = HistoryStore(file)
        reader.add(record("a", now - 1_000L))
        assertEquals(1, reader.list().size)

        // 另一实例追加：文件长度变化 → 本实例缓存失效
        HistoryStore(file).add(record("b-longer-id-${"x".repeat(40)}", now))
        assertEquals(2, reader.list().size)
        assertEquals("b-longer-id-${"x".repeat(40)}", reader.list().first().id)
    }

    @Test
    fun `外部直接改写文件后缓存失效`() {
        val now = System.currentTimeMillis()
        val store = HistoryStore(file)
        store.add(record("a", now))
        assertEquals(1, store.list().size)

        val external = JSONObject().put("version", 1).put(
            "records",
            JSONArray().apply {
                put(HistoryCodec.encodeRecord(record("external-1", now)))
                put(HistoryCodec.encodeRecord(record("external-2", now)))
            },
        )
        file.writeText(external.toString())
        assertEquals(setOf("external-1", "external-2"), store.list().map { it.id }.toSet())
    }

    @Test
    fun `损坏文件抛 CorruptDataException 并保留现场且不覆盖`() {
        file.writeText("{broken history")
        val store = HistoryStore(file)
        try {
            store.list()
            fail("损坏的历史文件必须抛 CorruptDataException")
        } catch (e: CorruptDataException) {
            assertTrue(e.message!!.contains("history.json"))
        }
        assertEquals("{broken history", file.readText())
        assertEquals("{broken history", File(dir, "history.json.corrupt").readText())
    }

    @Test
    fun `clear 删除文件并清空缓存`() {
        val now = System.currentTimeMillis()
        val store = HistoryStore(file)
        store.add(record("a", now))
        assertEquals(1, store.list().size)

        store.clear()
        assertFalse(file.exists())
        assertTrue(store.list().isEmpty())
        assertTrue(HistoryStore(file).list().isEmpty())
    }
}
