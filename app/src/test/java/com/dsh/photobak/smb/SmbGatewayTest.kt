package com.dsh.photobak.smb

import com.dsh.photobak.data.SmbConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SmbGatewayTest {

    private val fs = FakeSmbFs()
    private val logs = ArrayList<String>()
    private val connection = SmbConnection(host = "nas", share = "photo", user = "u", password = "p")

    private fun gateway(conn: SmbConnection = connection) = SmbGateway(conn, fs) { logs += it }

    // ---------- URL / 共享解析 ----------

    @Test
    fun `URL 构造与拆分保持原有规则`() {
        val gw = gateway()
        assertEquals("smb://nas/", gw.rootUrl())
        assertEquals("smb://nas/photo/", gw.shareUrl("photo"))
        assertEquals("smb://nas/photo/a/b/", gw.dirUrl("photo", "/a/b/"))
        assertEquals("smb://nas/photo/", gw.dirUrl("photo", ""))
        // 子文件 URL 不补尾斜杠，对应原 SmbFile(parent, name)
        assertEquals("smb://nas/photo/a/b/c.jpg", gw.childUrl("photo", "a/b", "c.jpg"))
    }

    @Test
    fun `dirKey 忽略共享与目录大小写及首尾斜杠`() {
        val gw = gateway()
        assertEquals(gw.dirKey("Photo", "/Backup/2026/"), gw.dirKey("photo", "backup/2026"))
        assertEquals("photo|", gw.dirKey("photo", ""))
    }

    @Test
    fun `listShares 返回排序后的共享名`() {
        fs.putDir("music")
        fs.putDir("photo")
        fs.putDir("backup")
        assertEquals(listOf("backup", "music", "photo"), gateway().listShares())
    }

    @Test
    fun `listShares 根为空返回空列表`() {
        assertTrue(gateway().listShares().isEmpty())
    }

    @Test
    fun `resolveShare 配置共享可用时不枚举共享`() {
        fs.putDir("photo")
        val gw = gateway()
        assertEquals("photo", gw.resolveShare())
        assertTrue("配置共享可用时不该列根共享", fs.listCalls.isEmpty())
    }

    @Test
    fun `resolveShare 配置共享不可用时自动切换到 sdX 共享并记日志`() {
        fs.putDir("sdb2")
        fs.putDir("photos")
        val gw = gateway(connection.copy(share = "sda2"))
        assertEquals("sdb2", gw.resolveShare())
        assertTrue(logs.any { it.contains("自动切换为 sdb2") })
    }

    @Test
    fun `resolveShare 无 sdX 匹配时抛错并列出可用共享`() {
        fs.putDir("music")
        fs.putDir("photo")
        val gw = gateway(connection.copy(share = "sda2"))
        val e = runCatching { gw.resolveShare() }.exceptionOrNull()
        assertTrue(e is IOException)
        assertEquals("共享 sda2 不存在，可用：music, photo", e?.message)
    }

    @Test
    fun `resolveShare 一个共享都列不出时抛无法连接`() {
        val gw = gateway(connection.copy(share = "sda2"))
        val e = runCatching { gw.resolveShare() }.exceptionOrNull()
        assertTrue(e is IOException)
        assertEquals("无法连接 \\\\nas\\sda2", e?.message)
    }

    // ---------- 目录快照与缓存 ----------

    @Test
    fun `snapshot 列出目录并缓存 只列一次`() {
        fs.putDir("photo/Backup")
        fs.putFile("photo/Backup/IMG_1.JPG", "12345")
        val gw = gateway()

        val first = gw.snapshot("photo", "Backup")
        val second = gw.snapshot("photo", "Backup")

        assertNotNull(first)
        assertEquals(5L, first!!["img_1.jpg"])
        assertSame(first, second)
        assertEquals(1, fs.listCalls.count { it == "photo/Backup" })
        assertFalse("目录已存在不该再 mkdirs", fs.calls.any { it.startsWith("MKDIRS:photo/Backup") })
    }

    @Test
    fun `snapshot 忽略子目录并记录小写文件名`() {
        fs.putDir("photo/Backup/sub")
        fs.putFile("photo/Backup/A.JPG", "1234567890")
        fs.putFile("photo/Backup/b.jpg", "123")
        val snap = gateway().snapshot("photo", "Backup")!!
        assertEquals(setOf("a.jpg", "b.jpg"), snap.keys)
        assertEquals(10L, snap["a.jpg"])
        assertEquals(3L, snap["b.jpg"])
    }

    @Test
    fun `snapshot 目录不存在时自动创建并标记已确认`() {
        fs.putDir("photo")
        val gw = gateway()
        val snap = gw.snapshot("photo", "NewDir")
        assertNotNull(snap)
        assertTrue(snap!!.isEmpty())
        assertTrue(fs.calls.any { it == "MKDIRS:photo/NewDir" })
        assertTrue(gw.isDirEnsured("photo", "NewDir"))
    }

    @Test
    fun `snapshot 列目录失败返回 null 且不缓存`() {
        fs.putDir("photo/Backup")
        fs.putFile("photo/Backup/a.jpg", "1")
        fs.fail(FakeSmbFs.Op.LIST) { it == "photo/Backup" }
        val gw = gateway()

        assertNull(gw.snapshot("photo", "Backup"))

        fs.fail(FakeSmbFs.Op.LIST) { false }
        val retried = gw.snapshot("photo", "Backup")
        assertNotNull(retried)
        assertEquals(1L, retried!!["a.jpg"])
    }

    @Test
    fun `snapshot 缓存键忽略大小写`() {
        fs.putDir("photo/Backup")
        val gw = gateway()
        val first = gw.snapshot("photo", "Backup")
        val second = gw.snapshot("PHOTO", "backup/")
        assertSame(first, second)
        assertEquals(1, fs.listCalls.size)
    }

    @Test
    fun `snapshot 中单个文件大小读不到记为 -1`() {
        fs.putDir("photo/Backup")
        fs.putFile("photo/Backup/x.bin", "abc")
        fs.putFile("photo/Backup/y.bin", "abcd")
        fs.fail(FakeSmbFs.Op.LENGTH) { it == "photo/Backup/x.bin" }
        val snap = gateway().snapshot("photo", "Backup")!!
        assertEquals(-1L, snap["x.bin"])
        assertEquals(4L, snap["y.bin"])
    }

    @Test
    fun `ensureDir 创建一次后不再探测`() {
        fs.putDir("photo")
        val gw = gateway()
        gw.ensureDir("photo", "A/B")
        gw.ensureDir("photo", "a/b/")
        assertTrue(fs.has("photo/A/B"))
        assertEquals(1, fs.calls.count { it == "EXISTS:photo/A/B" })
        assertEquals(1, fs.calls.count { it == "MKDIRS:photo/A/B" })
    }

    @Test
    fun `ensureDir 已存在的目录只探测不创建`() {
        fs.putDir("photo/Existing")
        val gw = gateway()
        gw.ensureDir("photo", "Existing")
        assertEquals(1, fs.calls.count { it == "EXISTS:photo/Existing" })
        assertFalse(fs.calls.any { it.startsWith("MKDIRS:photo/Existing") })
    }
}
