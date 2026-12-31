package com.dsh.photobak.smb

import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.domain.plan.UploadIntegrity
import com.dsh.photobak.util.BackupVerify
import com.dsh.photobak.util.DirListing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SmbReaderTest {

    private val fs = FakeSmbFs()
    private val logs = ArrayList<String>()
    private val connection = SmbConnection(host = "nas", share = "photo", user = "u", password = "p")
    private val gateway = SmbGateway(connection, fs) { logs += it }
    private val reader = SmbReader(gateway)

    // ---------- 目录浏览 ----------

    @Test
    fun `listDirs 只返回子目录并按名称忽略大小写排序`() {
        fs.putDir("photo/b")
        fs.putDir("photo/A")
        fs.putFile("photo/x.jpg", "1")
        assertEquals(listOf("A", "b"), reader.listDirs("photo", "").map { it.name })
    }

    @Test
    fun `listDirs 读取失败向上抛异常`() {
        fs.putDir("photo")
        fs.fail(FakeSmbFs.Op.LIST) { it == "photo/nope" }
        assertTrue(runCatching { reader.listDirs("photo", "nope") }.exceptionOrNull() is IOException)
    }

    @Test
    fun `dirExists 存在 不存在 查询异常三种情况`() {
        fs.putDir("photo/Backup")
        assertTrue(reader.dirExists("photo", "Backup"))
        assertFalse(reader.dirExists("photo", "Other"))
        fs.fail(FakeSmbFs.Op.EXISTS) { it == "photo/Backup" }
        assertFalse("探测异常按不存在处理", reader.dirExists("photo", "Backup"))
    }

    @Test
    fun `exists 判定文件存在且空路径为 false`() {
        fs.putFile("photo/Backup/a.jpg", "1")
        assertTrue(reader.exists("photo", "Backup/a.jpg"))
        assertTrue(reader.exists("photo", "/Backup/a.jpg/"))
        assertFalse(reader.exists("photo", "Backup/b.jpg"))
        assertFalse(reader.exists("photo", "  "))
    }

    @Test
    fun `exists 查询异常向上抛 不当作不存在`() {
        fs.putFile("photo/Backup/a.jpg", "1")
        fs.fail(FakeSmbFs.Op.EXISTS) { it == "photo/Backup/a.jpg" }
        assertTrue(runCatching { reader.exists("photo", "Backup/a.jpg") }.exceptionOrNull() is IOException)
    }

    @Test
    fun `isDirEmpty 空目录为 true 有内容为 false`() {
        fs.putDir("photo/Empty")
        fs.putFile("photo/Full/a.jpg", "1")
        assertTrue(reader.isDirEmpty("photo", "Empty"))
        assertFalse(reader.isDirEmpty("photo", "Full"))
    }

    // ---------- listFileNames ----------

    @Test
    fun `listFileNames 返回文件集合且不含子目录`() {
        fs.putFile("photo/Backup/a.jpg", "1")
        fs.putFile("photo/Backup/B.JPG", "22")
        fs.putDir("photo/Backup/sub")
        assertEquals(DirListing.Found(setOf("a.jpg", "B.JPG")), reader.listFileNames("photo", "Backup"))
    }

    @Test
    fun `listFileNames 空目录返回空集合`() {
        fs.putDir("photo/Backup")
        assertEquals(DirListing.Found(emptySet<String>()), reader.listFileNames("photo", "Backup"))
    }

    @Test
    fun `listFileNames 目录不存在返回 Missing`() {
        fs.putDir("photo")
        assertEquals(DirListing.Missing, reader.listFileNames("photo", "Backup"))
    }

    @Test
    fun `listFileNames 探测抛异常返回 Unknown 并记日志`() {
        fs.putDir("photo/Backup")
        fs.fail(FakeSmbFs.Op.EXISTS) { it == "photo/Backup" }
        assertEquals(DirListing.Unknown, reader.listFileNames("photo", "Backup"))
        assertTrue(logs.any { it.contains("远端目录探测失败") })
    }

    @Test
    fun `listFileNames 列目录抛异常返回 Unknown 并记日志`() {
        fs.putDir("photo/Backup")
        fs.fail(FakeSmbFs.Op.LIST) { it == "photo/Backup" }
        assertEquals(DirListing.Unknown, reader.listFileNames("photo", "Backup"))
        assertTrue(logs.any { it.contains("远端目录列出失败") })
    }

    // ---------- scanFiles ----------

    @Test
    fun `scanFiles 递归收集文件大小与时间并跳过隐藏项与系统目录`() {
        fs.putFile("photo/root/a.jpg", "0123456789", lastModified = 200L, createTime = 100L)
        fs.putFile("photo/root/Camera/b.jpg", "01234567890123456789", lastModified = 300L, createTime = 150L)
        fs.putFile("photo/root/Camera/2023/c.jpg", "012345678901234567890123456789", lastModified = 400L)
        fs.putFile("photo/root/.hidden", "x")
        fs.putFile("photo/root/.photobak-aaaa.part", "x")
        fs.putFile("photo/root/\$RECYCLE.BIN/old.jpg", "x")
        fs.putFile("photo/root/@eaDir/thumb.jpg", "x")
        fs.putFile("photo/root/\$foo", "x")

        val scan = reader.scanFiles("photo", "root")

        assertEquals(listOf("root/a.jpg", "root/Camera/b.jpg", "root/Camera/2023/c.jpg"), scan.files.map { it.path })
        assertEquals(10L, scan.files[0].size)
        assertEquals(100L, scan.files[0].createdAt)
        assertEquals(200L, scan.files[0].modifiedAt)
        assertEquals(20L, scan.files[1].size)
        assertEquals(30L, scan.files[2].size)
        assertEquals(3, scan.dirs)
        assertEquals(0, scan.failedDirs)
        assertFalse(scan.truncated)
    }

    @Test
    fun `scanFiles 遵守深度上限`() {
        fs.putFile("photo/root/a.jpg", "1")
        fs.putFile("photo/root/Camera/b.jpg", "1")
        fs.putFile("photo/root/Camera/2023/c.jpg", "1")

        val scan = reader.scanFiles("photo", "root", maxDepth = 1)

        assertEquals(listOf("root/a.jpg", "root/Camera/b.jpg"), scan.files.map { it.path })
        assertEquals(2, scan.dirs)
    }

    @Test
    fun `scanFiles 达到文件数上限时标记截断`() {
        for (i in 1..5) fs.putFile("photo/root/f$i.jpg", "1")

        val scan = reader.scanFiles("photo", "root", maxFiles = 2)

        assertEquals(2, scan.files.size)
        assertTrue(scan.truncated)
    }

    @Test
    fun `scanFiles 单个目录失败不中断整轮`() {
        fs.putFile("photo/root/a.jpg", "1")
        fs.putFile("photo/root/Bad/bad.jpg", "1")
        fs.putFile("photo/root/Good/good.jpg", "1")
        fs.fail(FakeSmbFs.Op.LIST) { it == "photo/root/Bad" }

        val scan = reader.scanFiles("photo", "root")

        assertEquals(listOf("root/a.jpg", "root/Good/good.jpg"), scan.files.map { it.path })
        assertEquals(1, scan.failedDirs)
        assertEquals(2, scan.dirs)
        assertTrue(logs.any { it.contains("去重扫描失败") })
    }

    @Test
    fun `scanFiles 根目录不存在时记为失败目录`() {
        fs.putDir("photo")
        val scan = reader.scanFiles("photo", "missing")
        assertTrue(scan.files.isEmpty())
        assertEquals(0, scan.dirs)
        assertEquals(1, scan.failedDirs)
        assertFalse(scan.truncated)
    }

    // ---------- 空间与校验 ----------

    @Test
    fun `availableBytes 返回剩余空间 0 或异常为 null`() {
        fs.diskFreeBytes = 987654321L
        assertEquals(987654321L, reader.availableBytes("photo"))
        fs.diskFreeBytes = 0L
        assertNull("服务器不提供空间信息时返回 null", reader.availableBytes("photo"))
        fs.fail(FakeSmbFs.Op.DISK_FREE)
        assertNull("查询失败时返回 null", reader.availableBytes("photo"))
    }

    @Test
    fun `listFileSizes 返回小写名称与大小并忽略子目录`() {
        fs.putFile("photo/Backup/A.JPG", "1234")
        fs.putFile("photo/Backup/b.jpg", "12")
        fs.putDir("photo/Backup/sub")
        val result = reader.listFileSizes("photo", "Backup")
        assertEquals(BackupVerify.DirSizes.Found(mapOf("a.jpg" to 4L, "b.jpg" to 2L)), result)
    }

    @Test
    fun `listFileSizes 大小读不到的条目记 -1`() {
        fs.putFile("photo/Backup/a.jpg", "1234")
        fs.fail(FakeSmbFs.Op.LENGTH) { it == "photo/Backup/a.jpg" }
        val result = reader.listFileSizes("photo", "Backup") as BackupVerify.DirSizes.Found
        assertEquals(-1L, result.sizes["a.jpg"])
    }

    @Test
    fun `listFileSizes 目录不存在 Missing 读取失败 Unknown`() {
        fs.putDir("photo")
        assertEquals(BackupVerify.DirSizes.Missing, reader.listFileSizes("photo", "Backup"))
        fs.putDir("photo/Backup")
        fs.fail(FakeSmbFs.Op.LIST) { it == "photo/Backup" }
        assertEquals(BackupVerify.DirSizes.Unknown, reader.listFileSizes("photo", "Backup"))
        assertTrue(logs.any { it.contains("远端目录列出失败") })
    }

    @Test
    fun `digest 计算远端文件大小与 SHA-256`() {
        fs.putFile("photo/Backup/a.txt", "hello world")
        val d = reader.digest("photo", "Backup/a.txt")!!
        assertEquals(11L, d.size)
        assertEquals("b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9", d.sha256)
    }

    @Test
    fun `digest 空文件返回空内容的哈希`() {
        fs.putFile("photo/Backup/empty.txt", ByteArray(0))
        val d = reader.digest("photo", "Backup/empty.txt")!!
        assertEquals(0L, d.size)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", d.sha256)
    }

    @Test
    fun `digest 文件不存在或路径为空返回 null`() {
        fs.putDir("photo/Backup")
        assertNull(reader.digest("photo", "Backup/missing.txt"))
        assertNull(reader.digest("photo", "  "))
    }

    @Test
    fun `digest 读取失败向上抛异常`() {
        fs.putFile("photo/Backup/a.txt", "hello")
        fs.fail(FakeSmbFs.Op.OPEN_INPUT) { it == "photo/Backup/a.txt" }
        val e = runCatching { reader.digest("photo", "Backup/a.txt") }.exceptionOrNull()
        assertTrue(e is IOException)
    }

    @Test
    fun `digest 结果与本地 SHA-256 一致`() {
        val payload = ByteArray(300_000) { (it % 251).toByte() }
        fs.putFile("photo/Backup/big.bin", payload)
        val d = reader.digest("photo", "Backup/big.bin")!!
        assertEquals(payload.size.toLong(), d.size)
        assertEquals(UploadIntegrity.hex(java.security.MessageDigest.getInstance("SHA-256").digest(payload)), d.sha256)
    }
}
