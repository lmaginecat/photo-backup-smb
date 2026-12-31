package com.dsh.photobak.data

import com.dsh.photobak.testutil.Golden
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

/** BackupIndex：dirty + flush、v1→v2 升级、scope 重置、损坏重置与持久化往返。 */
class BackupIndexTest {

    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "photobak-index-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
        file = File(dir, "backup-index-p1.json")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun index(scope: String = "scope-a"): BackupIndex = BackupIndex(file, scope)

    @Test
    fun `add 后 flush 新实例可读回键与哈希`() {
        val idx = index()
        idx.add("k1", "hash1")
        idx.add("k2")
        idx.flush()

        val reloaded = index()
        assertTrue(reloaded.contains("k1"))
        assertTrue(reloaded.contains("k2"))
        assertEquals("hash1", reloaded.hashOf("k1"))
        assertNull(reloaded.hashOf("k2"))
        assertEquals(mapOf("k1" to "hash1", "k2" to ""), reloaded.entries())
        assertEquals(2, reloaded.count())

        val root = JSONObject(file.readText())
        assertEquals(2, root.getInt("version"))
        assertEquals(1, root.getInt("schemaVersion"))
        assertEquals("scope-a", root.getString("scope"))
        assertEquals(2, root.getJSONArray("keys").length())
        assertFalse(File(dir, "backup-index-p1.json.tmp").exists())
    }

    @Test
    fun `未 flush 不写盘 干净索引 flush 不重复写`() {
        val idx = index()
        idx.add("k1", "h")
        assertFalse(file.exists())

        idx.flush()
        assertTrue(file.exists())
        val text = file.readText()

        idx.flush() // dirty=false：不重写
        assertEquals(text, file.readText())

        val reloaded = index()
        reloaded.flush() // 载入无变更：dirty=false
        assertEquals(text, file.readText())
    }

    @Test
    fun `v1 旧索引读取不丢条目 并在 flush 时升级为 version 2`() {
        val legacyText = Golden.text("backup-index-v1.json")
        file.writeText(legacyText)
        val scope = "ALBUM|-1234567890|PhotoBackup/Camera|YEAR_MONTH"

        val idx = index(scope)
        val key = "album|-1234567890|1001|IMG_0001.jpg|3145728|1766800000000"
        assertTrue(idx.contains(key))
        assertNull(idx.hashOf(key)) // 旧索引没有哈希

        idx.flush()
        val root = JSONObject(file.readText())
        assertEquals(2, root.getInt("version"))
        assertEquals(1, root.getInt("schemaVersion"))
        assertEquals(scope, root.getString("scope"))
        assertEquals(2, root.getJSONArray("keys").length())
        assertEquals(0, root.getJSONObject("hashes").length())

        // 升级后再次读取不再是 legacy，条目保留，且不会再次置脏
        val reloaded = index(scope)
        assertTrue(reloaded.contains(key))
        val upgradedText = file.readText()
        reloaded.flush()
        assertEquals(upgradedText, file.readText())
    }

    @Test
    fun `scope 变更时清单重置 并按新 scope 写回`() {
        file.writeText(
            JSONObject()
                .put("version", 2)
                .put("schemaVersion", 1)
                .put("scope", "old-scope")
                .put("keys", org.json.JSONArray(listOf("k1", "k2")))
                .put("hashes", JSONObject().put("k1", "h1"))
                .toString()
        )
        val idx = index(scope = "new-scope")
        assertFalse(idx.contains("k1"))
        assertEquals(0, idx.count())

        idx.flush()
        val root = JSONObject(file.readText())
        assertEquals("new-scope", root.getString("scope"))
        assertEquals(0, root.getJSONArray("keys").length())
        assertEquals(0, root.getJSONObject("hashes").length())
    }

    @Test
    fun `缺 scope 的老清单被接管不丢条目 并补写 scope`() {
        file.writeText(
            JSONObject()
                .put("version", 2)
                .put("schemaVersion", 1)
                .put("scope", "")
                .put("keys", org.json.JSONArray(listOf("k1")))
                .put("hashes", JSONObject().put("k1", "h1"))
                .toString()
        )
        val idx = index(scope = "scope-new")
        assertTrue(idx.contains("k1"))
        assertEquals("h1", idx.hashOf("k1"))

        idx.flush()
        val root = JSONObject(file.readText())
        assertEquals("scope-new", root.getString("scope"))
        assertEquals("h1", root.getJSONObject("hashes").getString("k1"))
    }

    @Test
    fun `损坏索引按首次备份处理 保留 corrupt 副本并可重新写入`() {
        file.writeText("{broken index")
        val idx = index()
        assertEquals(0, idx.count())
        assertEquals("{broken index", file.readText())
        assertEquals("{broken index", File(dir, "backup-index-p1.json.corrupt").readText())

        idx.add("k1", "h1")
        idx.flush()
        assertTrue(index().contains("k1"))
        assertEquals("{broken index", File(dir, "backup-index-p1.json.corrupt").readText())
    }

    @Test
    fun `remove 后 flush 持久化 不存在的键与重复 add 不置脏`() {
        val idx = index()
        idx.add("k1", "h1")
        idx.add("k2", "h2")
        idx.flush()

        val text = file.readText()
        val second = index()
        second.remove("absent")
        second.add("k1") // 已有同键且未给新哈希：不改动
        second.flush()
        assertEquals(text, file.readText())

        second.remove("k1")
        second.flush()
        val reloaded = index()
        assertFalse(reloaded.contains("k1"))
        assertTrue(reloaded.contains("k2"))
        assertEquals("h2", reloaded.hashOf("k2"))
    }

    @Test
    fun `已有键补充新哈希会置脏并写回`() {
        val idx = index()
        idx.add("k1")
        idx.flush()
        assertNull(index().hashOf("k1"))

        val second = index()
        second.add("k1", "sha-256")
        second.flush()
        assertEquals("sha-256", index().hashOf("k1"))
    }

    @Test
    fun `clear 写回空清单`() {
        val idx = index()
        idx.add("k1", "h1")
        idx.flush()

        idx.clear()
        assertTrue(file.exists())
        val root = JSONObject(file.readText())
        assertEquals(0, root.getJSONArray("keys").length())
        assertEquals(0, index().count())
    }
}
