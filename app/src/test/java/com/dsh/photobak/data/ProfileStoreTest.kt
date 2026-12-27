package com.dsh.photobak.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * ProfileStore 的 P0-2 回归：损坏文件必须报错并保留，绝不能被当成"没有任务"再被 save 覆盖。
 */
class ProfileStoreTest {

    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "photobak-profile-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
        file = File(dir, "profiles.json")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun profile(id: String = "p1", name: String = "Camera") =
        BackupProfile(id = id, name = name, sourceTreeUri = "content://tree/x")

    @Test
    fun `save then list round trips`() {
        val store = ProfileStore(file)
        store.save(profile("p1", "Camera"))
        store.save(profile("p2", "Screenshots"))

        val all = ProfileStore(file).list()
        assertEquals(listOf("Camera", "Screenshots"), all.map { it.name })
    }

    @Test
    fun `save updates existing by id`() {
        val store = ProfileStore(file)
        store.save(profile("p1", "Old"))
        store.save(profile("p1", "New"))

        val all = ProfileStore(file).list()
        assertEquals(1, all.size)
        assertEquals("New", all.first().name)
    }

    @Test
    fun `corrupt file throws and is preserved, not treated as empty`() {
        file.writeText("{broken json")
        val store = ProfileStore(file)

        try {
            store.list()
            fail("损坏的 profiles.json 必须抛 CorruptDataException")
        } catch (e: CorruptDataException) {
            assertTrue(e.message!!.contains("profiles.json"))
        }

        // 原文件原样保留，同时留下 .corrupt 现场
        assertEquals("{broken json", file.readText())
        assertEquals("{broken json", File(dir, "profiles.json.corrupt").readText())
        // 不允许生成 .tmp 半成品
        assertFalse(File(dir, "profiles.json.tmp").exists())
    }

    @Test
    fun `save refuses to overwrite corrupt file with a single profile`() {
        file.writeText("{broken json")
        val store = ProfileStore(file)

        try {
            store.save(profile("p1", "Camera"))
            fail("损坏文件上保存必须失败，而不是把整份配置覆盖成 1 条")
        } catch (e: CorruptDataException) {
            // expected
        }

        // 关键断言：没有被写成"只有 Camera 一条"的新文件
        assertEquals("{broken json", file.readText())
    }

    @Test
    fun `setAutoEnabled and delete also refuse corrupt file`() {
        file.writeText("{broken json")
        val store = ProfileStore(file)

        runCatching { store.setAutoEnabled("p1", true) }
            .onSuccess { fail("损坏文件上 setAutoEnabled 必须失败") }
        runCatching { store.delete("p1") }
            .onSuccess { fail("损坏文件上 delete 必须失败") }

        assertEquals("{broken json", file.readText())
    }

    @Test
    fun `write leaves no tmp file behind`() {
        val store = ProfileStore(file)
        store.save(profile("p1", "Camera"))

        assertTrue(file.exists())
        assertFalse(File(dir, "profiles.json.tmp").exists())
    }
}
