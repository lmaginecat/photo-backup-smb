package com.dsh.photobak.data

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

/**
 * 原子写与损坏检测：P0-2 的单测。
 *
 * 用纯 JVM 临时目录验证三件事：
 * 1. 写入成功且不留 .tmp；覆盖写后内容是新的；
 * 2. 解析失败抛 CorruptDataException，同时原文件不动、.corrupt 副本保留现场；
 * 3. 损坏文件不会被后续写入悄悄覆盖掉。
 */
class AtomicFilesTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "photobak-atomic-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun `writeText writes content and leaves no tmp`() {
        val file = File(dir, "data.json")
        AtomicFiles.writeText(file, "第一版内容")

        assertEquals("第一版内容", file.readText())
        assertFalse(File(dir, "data.json.tmp").exists())
    }

    @Test
    fun `writeText replaces existing content`() {
        val file = File(dir, "data.json")
        AtomicFiles.writeText(file, "old")
        AtomicFiles.writeText(file, "new")

        assertEquals("new", file.readText())
        assertFalse(File(dir, "data.json.tmp").exists())
    }

    @Test
    fun `writeText creates missing parent directory`() {
        val file = File(dir, "nested/deeper/data.json")
        AtomicFiles.writeText(file, "{}")

        assertTrue(file.exists())
        assertEquals("{}", file.readText())
    }

    @Test
    fun `readJson returns null for missing file without side effects`() {
        val file = File(dir, "missing.json")

        assertNull(AtomicFiles.readJson(file) { it })
        assertFalse(file.exists())
        assertFalse(File(dir, "missing.json.corrupt").exists())
    }

    @Test
    fun `readJson parses valid content`() {
        val file = File(dir, "ok.txt")
        file.writeText("a,b,c")

        val parsed = AtomicFiles.readJson(file) { it.split(",") }

        assertEquals(listOf("a", "b", "c"), parsed)
    }

    @Test
    fun `readJson throws on corrupt content and keeps original plus corrupt copy`() {
        val file = File(dir, "data.json")
        file.writeText("not-json")

        try {
            AtomicFiles.readJson(file) { JSONObject(it) }
            fail("损坏文件必须抛 CorruptDataException")
        } catch (e: CorruptDataException) {
            assertNotNull(e.message)
        }

        // 原文件保持原样，现场副本保留第一次损坏内容
        assertEquals("not-json", file.readText())
        val backup = File(dir, "data.json.corrupt")
        assertTrue(backup.exists())
        assertEquals("not-json", backup.readText())
    }

    @Test
    fun `corrupt copy is not overwritten by later corruption`() {
        val file = File(dir, "data.json")
        file.writeText("first-bad")
        runCatching { AtomicFiles.readJson(file) { JSONObject(it) } }

        file.writeText("second-bad")
        runCatching { AtomicFiles.readJson(file) { JSONObject(it) } }

        val backup = File(dir, "data.json.corrupt")
        assertEquals("first-bad", backup.readText())
    }
}
