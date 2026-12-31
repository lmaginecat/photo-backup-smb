package com.dsh.photobak.data.storage

import com.dsh.photobak.core.storage.SchemaException
import com.dsh.photobak.core.storage.SchemaMigrator
import com.dsh.photobak.core.storage.SchemaStep
import com.dsh.photobak.data.CorruptDataException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** JsonStore 统一读写：原子写、schemaVersion、损坏处理（R-A）、update 语义与路径锁并发。 */
class JsonStoreTest {

    private data class Doc(val version: Int = 1, val items: List<String> = emptyList())

    private object DocCodec : Codec<Doc> {
        override fun decode(root: JSONObject): Doc = Doc(
            version = root.optInt("version", 1),
            items = root.optJSONArray("items")?.let { array ->
                (0 until array.length()).map { array.optString(it) }
            } ?: emptyList(),
        )

        override fun encode(value: Doc): JSONObject {
            val array = JSONArray()
            value.items.forEach { array.put(it) }
            return JSONObject().put("version", value.version).put("items", array)
        }
    }

    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var locks: StoreLocks

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "photobak-jsonstore-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
        file = File(dir, "doc.json")
        locks = StoreLocks()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun store(
        codec: Codec<Doc> = DocCodec,
        schema: SchemaMigrator = SchemaMigrator(1, emptyList()),
        storeLocks: StoreLocks = locks,
    ): JsonStore<Doc> = JsonStore(file, codec, schema, storeLocks)

    private fun writeRaw(root: JSONObject) {
        file.writeText(root.toString())
    }

    @Test
    fun `文件不存在时 read 返回 null`() {
        assertNull(store().read())
    }

    @Test
    fun `write 后 read 往返一致 并写入 schemaVersion 同时保留 version`() {
        val s = store()
        s.write(Doc(version = 7, items = listOf("a", "b")))
        assertEquals(Doc(version = 7, items = listOf("a", "b")), s.read())

        val root = JSONObject(file.readText())
        assertEquals(7, root.getInt("version"))
        assertEquals(1, root.getInt("schemaVersion"))
        assertEquals(2, root.getJSONArray("items").length())
    }

    @Test
    fun `write 不遗留 tmp 文件`() {
        store().write(Doc(items = listOf("a")))
        assertTrue(file.exists())
        assertFalse(File(dir, "doc.json.tmp").exists())
    }

    @Test
    fun `损坏 JSON 抛 CorruptDataException 保留原文件与 corrupt 副本`() {
        file.writeText("{not json")
        val s = store()
        try {
            s.read()
            fail("损坏文件必须抛 CorruptDataException")
        } catch (e: CorruptDataException) {
            assertTrue(e.message!!.contains("doc.json"))
        }
        assertEquals("{not json", file.readText())
        assertEquals("{not json", File(dir, "doc.json.corrupt").readText())
        assertFalse(File(dir, "doc.json.tmp").exists())
    }

    @Test
    fun `codec 解码异常同样按损坏处理`() {
        writeRaw(JSONObject().put("version", 1))
        val throwing = object : Codec<Doc> {
            override fun decode(root: JSONObject): Doc = throw IllegalArgumentException("bad field")
            override fun encode(value: Doc): JSONObject = DocCodec.encode(value)
        }
        try {
            store(codec = throwing).read()
            fail("解码异常必须包装成 CorruptDataException")
        } catch (e: CorruptDataException) {
            assertTrue(e.cause is IllegalArgumentException)
        }
        assertTrue(File(dir, "doc.json.corrupt").exists())
    }

    @Test
    fun `update 在缺失文件时传入 null 并写回结果`() {
        val result = store().update { current ->
            assertNull(current)
            Doc(items = listOf("first"))
        }
        assertEquals(Doc(items = listOf("first")), result)
        assertEquals(listOf("first"), store().read()!!.items)
    }

    @Test
    fun `update 返回 null 表示不写盘并返回当前文档`() {
        val missing = store()
        val returned = missing.update { null }
        assertNull(returned)
        assertFalse(file.exists())

        missing.write(Doc(items = listOf("keep")))
        val before = file.readText()
        val kept = missing.update { null }
        assertEquals(listOf("keep"), kept!!.items)
        assertEquals(before, file.readText())
    }

    @Test
    fun `update 在损坏文件上抛出 不执行 transform 不覆盖`() {
        file.writeText("{broken")
        val called = AtomicBoolean(false)
        try {
            store().update {
                called.set(true)
                Doc(items = listOf("x"))
            }
            fail("损坏文件上 update 必须失败")
        } catch (e: CorruptDataException) {
            // expected
        }
        assertFalse(called.get())
        assertEquals("{broken", file.readText())
    }

    @Test
    fun `schema 迁移步骤在读取时生效 写回带新版本号`() {
        writeRaw(JSONObject().put("version", 1).put("items", JSONArray(listOf("raw"))))
        val schema = SchemaMigrator(
            currentVersion = 2,
            steps = listOf(
                SchemaStep(1, 2) { root ->
                    root.put("version", 1).put("items", JSONArray(listOf("migrated")))
                }
            ),
        )
        val s = store(schema = schema)
        assertEquals(listOf("migrated"), s.read()!!.items)
        s.write(s.read()!!)
        val root = JSONObject(file.readText())
        assertEquals(2, root.getInt("schemaVersion"))
        assertEquals(1, root.getInt("version"))
        // 已升级文件再次读取幂等
        assertEquals(listOf("migrated"), s.read()!!.items)
    }

    @Test
    fun `schema 版本超前抛 SchemaException 不保留 corrupt 不覆盖`() {
        val raw = JSONObject().put("version", 1).put("schemaVersion", 5).put("items", JSONArray(listOf("a")))
        writeRaw(raw)
        val before = file.readText()
        try {
            store().read()
            fail("版本超前必须抛 SchemaException")
        } catch (e: SchemaException) {
            assertTrue(e.message!!.contains("高于"))
        }
        assertEquals(before, file.readText())
        assertFalse(File(dir, "doc.json.corrupt").exists())
    }

    @Test
    fun `缺少迁移步骤抛 SchemaException`() {
        writeRaw(JSONObject().put("version", 1).put("schemaVersion", 1).put("items", JSONArray()))
        val schema = SchemaMigrator(currentVersion = 3, steps = emptyList())
        try {
            store(schema = schema).read()
            fail("缺少迁移步骤必须抛 SchemaException")
        } catch (e: SchemaException) {
            assertTrue(e.message!!.contains("缺少"))
        }
        assertFalse(File(dir, "doc.json.corrupt").exists())
    }

    @Test
    fun `并发 update 跨实例共享路径锁 不丢更新`() {
        val shared = StoreLocks()
        val a = JsonStore(file, DocCodec, locks = shared)
        val b = JsonStore(file, DocCodec, locks = shared)
        val threads = 2
        val perThread = 10
        val start = CountDownLatch(1)
        val errors = AtomicReference<Throwable?>(null)
        val workers = (0 until threads).map { t ->
            Thread {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    val s = if (t == 0) a else b
                    repeat(perThread) { i ->
                        s.update { current ->
                            Doc(items = (current?.items ?: emptyList()) + "t$t-$i")
                        }
                    }
                } catch (e: Throwable) {
                    errors.compareAndSet(null, e)
                }
            }.also { it.start() }
        }
        start.countDown()
        workers.forEach { it.join(60_000) }
        errors.get()?.let { throw it }

        val items = store(storeLocks = shared).read()!!.items
        assertEquals(threads * perThread, items.size)
        assertEquals(threads * perThread, items.toSet().size)
    }

    @Test
    fun `locked 可重入 并可跨实例嵌套同一路径`() {
        val other = JsonStore(file, DocCodec, locks = locks)
        val s = store()
        val value = s.locked {
            other.locked {
                s.locked { 99 }
            }
        }
        assertEquals(99, value)
    }

    @Test
    fun `只读文件不存在时 write 会创建父目录与文件`() {
        val nested = File(dir, "a/b/c/doc.json")
        val s = JsonStore(nested, DocCodec, locks = locks)
        s.write(Doc(items = listOf("x")))
        assertNotNull(s.read())
        assertTrue(nested.exists())
    }

    @Test
    fun `首次写回 v1 旧文件前保留原样 bak 且只保留最早一份`() {
        val legacy = JSONObject()
            .put("version", 1)
            .put("items", JSONArray(listOf("old")))
            .toString()
        file.writeText(legacy)
        val s = store()

        s.write(Doc(items = listOf("new")))
        val bak = File(dir, "doc.json.bak")
        assertTrue(bak.exists())
        assertEquals(legacy, bak.readText())
        assertEquals(listOf("new"), s.read()!!.items)
        assertEquals(1, JSONObject(file.readText()).getInt("schemaVersion"))

        // 第二次写不改写最早那份 .bak，也不遗留 .tmp
        s.write(Doc(items = listOf("newer")))
        assertEquals(legacy, bak.readText())
        assertFalse(File(dir, "doc.json.bak.tmp").exists())
    }

    @Test
    fun `v2 自己写出的文件不生成 bak`() {
        val s = store()
        s.write(Doc(items = listOf("a")))
        s.write(Doc(items = listOf("b")))
        assertFalse(File(dir, "doc.json.bak").exists())
    }

    @Test
    fun `只读旧文件不会生成 bak`() {
        file.writeText(JSONObject().put("version", 1).put("items", JSONArray(listOf("old"))).toString())
        assertEquals(listOf("old"), store().read()!!.items)
        assertFalse(File(dir, "doc.json.bak").exists())
    }

    @Test
    fun `低于当前 schema 的旧版本文件写回前同样备份`() {
        val legacy = JSONObject()
            .put("version", 1)
            .put("schemaVersion", 1)
            .put("items", JSONArray(listOf("raw")))
            .toString()
        file.writeText(legacy)
        val schema = SchemaMigrator(
            currentVersion = 2,
            steps = listOf(SchemaStep(1, 2) { root -> root.put("items", JSONArray(listOf("migrated"))) }),
        )
        val s = store(schema = schema)
        val read = s.read()!!
        assertEquals(listOf("migrated"), read.items)
        s.write(read)
        assertEquals(legacy, File(dir, "doc.json.bak").readText())
        assertEquals(2, JSONObject(file.readText()).getInt("schemaVersion"))
    }
}
