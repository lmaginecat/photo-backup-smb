package com.dsh.photobak.smb

import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.Layout
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.domain.path.RemotePath
import com.dsh.photobak.domain.plan.UploadIntegrity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SmbWriterTest {

    private val fs = FakeSmbFs()
    private val logs = ArrayList<String>()
    private val connection = SmbConnection(host = "nas", share = "photo", user = "u", password = "p")
    private val gateway = SmbGateway(connection, fs) { logs += it }
    private val reader = SmbReader(gateway)
    private val writer = SmbWriter(gateway, reader)

    /** 模拟下一轮任务：全新 gateway 缓存，快照重新从远端列目录。 */
    private fun newWriter(): SmbWriter {
        val gw = SmbGateway(connection, fs) { logs += it }
        return SmbWriter(gw, SmbReader(gw))
    }

    private fun source(
        name: String,
        size: Long,
        lastModified: Long = 1_700_000_000_000L,
        token: String = "content://media/$name",
    ) = SmbUploadSource(name, size, lastModified, token)

    private fun partNameFor(src: SmbUploadSource): String =
        UploadIntegrity.tempName(UploadIntegrity.fileToken(src.token, src.size, src.lastModified))

    private fun sha256(bytes: ByteArray): String =
        UploadIntegrity.hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun upload(
        w: SmbWriter = writer,
        src: SmbUploadSource,
        content: ByteArray,
        remoteBase: String = "Backup",
        layout: Layout = Layout.FLAT,
        policy: ConflictPolicy = ConflictPolicy.SKIP,
        share: String = "photo",
        onBytes: ((Long) -> Unit)? = null,
        checkpoint: (() -> Unit)? = null,
        openInput: (SmbUploadSource) -> InputStream? = { ByteArrayInputStream(content) },
        stallMs: Long = 0L,
    ): UploadResult = w.upload(
        source = src,
        share = share,
        remoteBase = remoteBase,
        layout = layout,
        policy = policy,
        openInput = openInput,
        onBytes = onBytes,
        checkpoint = checkpoint,
        stallMs = stallMs,
    )

    // ---------- upload 正常路径 ----------

    @Test
    fun `上传新文件写入远端并返回哈希`() {
        fs.putDir("photo")
        val content = "hello photo".toByteArray()
        val src = source("IMG_1.jpg", content.size.toLong())

        val res = upload(src = src, content = content)

        assertEquals(FileAction.UPLOADED, res.action)
        assertEquals("Backup/IMG_1.jpg", res.remotePath)
        assertEquals("", res.message)
        assertEquals(sha256(content), res.sha256)
        assertEquals(0L, res.resumedFrom)
        assertArrayEquals(content, fs.bytesOf("photo/Backup/IMG_1.jpg"))
        assertFalse("临时文件应已改名消失", fs.has("photo/Backup/${partNameFor(src)}"))
    }

    @Test
    fun `跳过策略遇到同名文件不读取源`() {
        fs.putFile("photo/Backup/IMG_1.jpg", "old-content")
        var opened = false

        val res = upload(
            src = source("IMG_1.jpg", 3),
            content = "new".toByteArray(),
            policy = ConflictPolicy.SKIP,
            openInput = { opened = true; ByteArrayInputStream("new".toByteArray()) },
        )

        assertEquals(FileAction.SKIPPED, res.action)
        assertEquals("Backup/IMG_1.jpg", res.remotePath)
        assertEquals("远端已有同名文件", res.message)
        assertFalse(opened)
        assertEquals("old-content", fs.textOf("photo/Backup/IMG_1.jpg"))
    }

    @Test
    fun `覆盖策略替换已有文件`() {
        fs.putFile("photo/Backup/IMG_1.jpg", "old-content")
        val res = upload(
            src = source("IMG_1.jpg", 3),
            content = "new".toByteArray(),
            policy = ConflictPolicy.OVERWRITE,
        )
        assertEquals(FileAction.UPLOADED, res.action)
        assertEquals("Backup/IMG_1.jpg", res.remotePath)
        assertEquals("new", fs.textOf("photo/Backup/IMG_1.jpg"))
    }

    @Test
    fun `重命名策略生成序号后缀并跳过已占用序号`() {
        fs.putFile("photo/Backup/IMG_1.jpg", "a")
        fs.putFile("photo/Backup/IMG_1 (1).jpg", "b")
        val res = upload(
            src = source("IMG_1.jpg", 3),
            content = "ccc".toByteArray(),
            policy = ConflictPolicy.RENAME,
        )
        assertEquals("Backup/IMG_1 (2).jpg", res.remotePath)
        assertEquals("ccc", fs.textOf("photo/Backup/IMG_1 (2).jpg"))
    }

    @Test
    fun `重命名策略比较文件名时忽略大小写`() {
        fs.putFile("photo/Backup/img_1.jpg", "a")
        val res = upload(
            src = source("IMG_1.jpg", 3),
            content = "ccc".toByteArray(),
            policy = ConflictPolicy.RENAME,
        )
        assertEquals("Backup/IMG_1 (1).jpg", res.remotePath)
    }

    @Test
    fun `分层布局按拍摄时间落入子目录`() {
        val lm = 1_700_000_000_000L
        val src = source("a.jpg", 3, lastModified = lm)
        val res = upload(src = src, content = "abc".toByteArray(), layout = Layout.YEAR_MONTH)
        val expected = RemotePath.join("Backup", RemotePath.subDir(Layout.YEAR_MONTH, lm), "a.jpg")
        assertEquals(expected, res.remotePath)
        assertTrue(fs.has("photo/$expected"))
    }

    @Test
    fun `目标目录不存在时自动创建`() {
        fs.putDir("photo")
        val res = upload(
            src = source("a.jpg", 3),
            content = "abc".toByteArray(),
            remoteBase = "Deep/Nested",
        )
        assertEquals("Deep/Nested/a.jpg", res.remotePath)
        assertTrue(fs.has("photo/Deep/Nested"))
        assertTrue(fs.calls.contains("MKDIRS:photo/Deep/Nested"))
    }

    @Test
    fun `进度回调单调递增且最终等于文件大小`() {
        val content = ByteArray(300_000) { (it % 251).toByte() }
        val progress = ArrayList<Long>()
        upload(src = source("big.bin", content.size.toLong()), content = content, onBytes = { progress += it })

        assertEquals(listOf(131_072L, 262_144L, 300_000L), progress)
    }

    @Test
    fun `暂停检查点每个块之前调用一次`() {
        val content = ByteArray(300_000)
        var calls = 0
        upload(
            src = source("big.bin", content.size.toLong()),
            content = content,
            checkpoint = { calls++ },
        )
        // 首次进入 1 次 + 4 次读循环（3 块数据 + 1 次 EOF 检查）
        assertEquals(5, calls)
    }

    @Test
    fun `时间戳回写为源文件修改时间`() {
        val lm = 1_600_000_000_000L
        upload(src = source("a.jpg", 3, lastModified = lm), content = "abc".toByteArray())
        assertEquals(lm, fs.lastModifiedOf("photo/Backup/a.jpg"))
    }

    @Test
    fun `时间戳回写失败不中断上传并记日志`() {
        fs.fail(FakeSmbFs.Op.SET_LAST_MODIFIED)
        val res = upload(src = source("a.jpg", 3, lastModified = 1_600_000_000_000L), content = "abc".toByteArray())
        assertEquals(FileAction.UPLOADED, res.action)
        assertTrue(logs.any { it.contains("时间戳回写失败") })
    }

    @Test
    fun `空文件上传成功且哈希为空内容`() {
        fs.putDir("photo")
        val res = upload(src = source("empty.txt", 0), content = ByteArray(0))
        assertEquals(FileAction.UPLOADED, res.action)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", res.sha256)
        assertTrue(fs.bytesOf("photo/Backup/empty.txt")!!.isEmpty())
    }

    // ---------- 断点续传 ----------

    @Test
    fun `暂停中止保留 part 下次新会话从断点续传`() {
        fs.putDir("photo")
        val content = ByteArray(300_000) { (it % 97).toByte() }
        val src = source("big.bin", content.size.toLong(), token = "t-big")
        val part = partNameFor(src)

        var calls = 0
        val err = runCatching {
            upload(src = src, content = content, checkpoint = {
                calls++
                // 第 1 次是进入时；第 2 次对应第一块写入；第 3 次在第二块写入前中止
                if (calls == 3) throw IllegalStateException("暂停中止")
            })
        }.exceptionOrNull()

        assertTrue(err is IllegalStateException)
        assertEquals(131_072, fs.bytesOf("photo/Backup/$part")?.size)
        assertFalse(fs.has("photo/Backup/big.bin"))

        val res = upload(w = newWriter(), src = src, content = content)

        assertEquals(FileAction.UPLOADED, res.action)
        assertEquals(131_072L, res.resumedFrom)
        assertEquals(sha256(content), res.sha256)
        assertArrayEquals(content, fs.bytesOf("photo/Backup/big.bin"))
        assertFalse(fs.has("photo/Backup/$part"))
        assertTrue(logs.any { it.contains("续传") && it.contains("big.bin") })
    }

    @Test
    fun `已有 part 时从断点追加并计算整个文件哈希`() {
        val src = source("a.bin", 10)
        val content = "0123456789".toByteArray()
        fs.putFile("photo/Backup/${partNameFor(src)}", content.copyOfRange(0, 5))

        val res = upload(w = newWriter(), src = src, content = content)

        assertEquals(5L, res.resumedFrom)
        assertEquals(sha256(content), res.sha256)
        assertArrayEquals(content, fs.bytesOf("photo/Backup/a.bin"))
        assertFalse(fs.has("photo/Backup/${partNameFor(src)}"))
    }

    @Test
    fun `残留 part 不小于源文件时丢弃并从头上传`() {
        val src = source("a.bin", 10)
        val content = "0123456789".toByteArray()
        fs.putFile("photo/Backup/${partNameFor(src)}", ByteArray(10) { 'x'.code.toByte() })

        val res = upload(w = newWriter(), src = src, content = content)

        assertEquals(0L, res.resumedFrom)
        assertArrayEquals(content, fs.bytesOf("photo/Backup/a.bin"))
    }

    @Test
    fun `快照里 part 大小未知时回退到远端查询`() {
        val src = source("a.bin", 10)
        val content = "0123456789".toByteArray()
        val partPath = "photo/Backup/${partNameFor(src)}"
        fs.putFile(partPath, content.copyOfRange(0, 4))
        // 仅第一次查询（构建目录快照时）失败记 -1，回退的远端 stat 能读到真实大小
        var lengthCalls = 0
        fs.fail(FakeSmbFs.Op.LENGTH) { it == partPath && lengthCalls++ == 0 }

        val res = upload(w = newWriter(), src = src, content = content)

        assertEquals(4L, res.resumedFrom)
        assertArrayEquals(content, fs.bytesOf("photo/Backup/a.bin"))
    }

    // ---------- 失败与回滚 ----------

    @Test
    fun `本地实际字节数与声明不符时删 part 并抛错`() {
        val src = source("a.jpg", 10)
        val err = runCatching { upload(src = src, content = "1234".toByteArray()) }.exceptionOrNull()
        assertEquals("上传不完整：已发送 4 B，本地 10 B", err?.message)
        assertFalse(fs.has("photo/Backup/a.jpg"))
        assertFalse(fs.has("photo/Backup/${partNameFor(src)}"))
    }

    @Test
    fun `改名后远端大小不符时清理目标并抛错`() {
        fs.putDir("photo/Backup")
        fs.lengthOverrides["photo/Backup/a.jpg"] = 99L
        val err = runCatching {
            upload(src = source("a.jpg", 4), content = "1234".toByteArray())
        }.exceptionOrNull()
        assertEquals("上传不完整：远端 99 B，本地 4 B", err?.message)
        assertFalse("不完整的目标应被清理", fs.has("photo/Backup/a.jpg"))
    }

    @Test
    fun `上传失败回滚快照里的文件名预占`() {
        fs.putFile("photo/Backup/a.jpg", "old")
        val src = source("a.jpg", 10)

        // 第一次：声明 10 字节实际只有 4 字节，在预占 `a (1).jpg` 之后失败
        val err = runCatching {
            upload(src = src, content = "1234".toByteArray(), policy = ConflictPolicy.RENAME)
        }.exceptionOrNull()
        assertTrue(err is IOException)

        // 第二次：同一快照下 `a (1).jpg` 已被回滚释放，应仍然选中它而不是 (2)
        val res = upload(src = src, content = "0123456789".toByteArray(), policy = ConflictPolicy.RENAME)
        assertEquals("Backup/a (1).jpg", res.remotePath)
        assertEquals("old", fs.textOf("photo/Backup/a.jpg"))
        assertEquals("0123456789", fs.textOf("photo/Backup/a (1).jpg"))
    }

    @Test
    fun `列目录失败时退化为逐文件探测仍按跳过策略跳过`() {
        fs.putFile("photo/Backup/IMG_1.jpg", "old")
        fs.fail(FakeSmbFs.Op.LIST) { it == "photo/Backup" }
        var opened = false

        val res = upload(
            src = source("IMG_1.jpg", 3),
            content = "new".toByteArray(),
            policy = ConflictPolicy.SKIP,
            openInput = { opened = true; ByteArrayInputStream("new".toByteArray()) },
        )

        assertEquals(FileAction.SKIPPED, res.action)
        assertFalse(opened)
        assertTrue(fs.calls.any { it == "EXISTS:photo/Backup/IMG_1.jpg" })
    }

    @Test
    fun `列目录失败时重命名仍按远端实际占用挑序号`() {
        fs.putFile("photo/Backup/IMG_1.jpg", "old")
        fs.fail(FakeSmbFs.Op.LIST) { it == "photo/Backup" }

        val res = upload(
            src = source("IMG_1.jpg", 3),
            content = "new".toByteArray(),
            policy = ConflictPolicy.RENAME,
        )

        assertEquals("Backup/IMG_1 (1).jpg", res.remotePath)
        assertEquals("new", fs.textOf("photo/Backup/IMG_1 (1).jpg"))
    }

    @Test
    fun `写入失败保留 part 供续传`() {
        fs.putDir("photo")
        fs.fail(FakeSmbFs.Op.OPEN_OUTPUT) { it.contains(".photobak-") }
        val src = source("a.jpg", 3)
        val err = runCatching { upload(src = src, content = "abc".toByteArray()) }.exceptionOrNull()
        assertTrue(err is IOException)
        assertFalse(fs.has("photo/Backup/a.jpg"))
    }

    @Test
    fun `卡死看门狗在长时间无进展时中止当前文件`() {
        val content = ByteArray(200_000) { 1 }
        val slow = object : InputStream() {
            private val inner = ByteArrayInputStream(content)
            private var first = true
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (first) {
                    first = false
                    Thread.sleep(30)
                }
                return inner.read(b, off, len)
            }
        }
        val src = source("slow.bin", content.size.toLong())

        val err = runCatching {
            upload(src = src, content = content, openInput = { slow }, stallMs = 1L)
        }.exceptionOrNull()

        assertTrue(err is IOException)
        assertTrue(err!!.message!!.contains("传输停滞"))
        assertFalse(fs.has("photo/Backup/slow.bin"))
    }

    @Test
    fun `并发同名上传通过快照预占拿到不同序号`() {
        fs.putFile("photo/Backup/a.jpg", "old")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit<UploadResult> {
                upload(
                    src = source("a.jpg", 3, token = "t1"),
                    content = "one".toByteArray(),
                    policy = ConflictPolicy.RENAME,
                    openInput = {
                        entered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        ByteArrayInputStream("one".toByteArray())
                    },
                )
            }
            assertTrue("第一路上传应进入 openInput（已完成预占）", entered.await(5, TimeUnit.SECONDS))

            val second = upload(
                src = source("a.jpg", 3, token = "t2"),
                content = "two".toByteArray(),
                policy = ConflictPolicy.RENAME,
            )
            release.countDown()
            val first = future.get(5, TimeUnit.SECONDS)

            assertEquals("Backup/a (1).jpg", first.remotePath)
            assertEquals("Backup/a (2).jpg", second.remotePath)
            assertEquals("one", fs.textOf("photo/Backup/a (1).jpg"))
            assertEquals("two", fs.textOf("photo/Backup/a (2).jpg"))
        } finally {
            pool.shutdownNow()
        }
    }

    // ---------- 删除与移动 ----------

    @Test
    fun `deleteFile 删除存在文件 不存在时为空操作`() {
        fs.putFile("photo/Backup/a.jpg", "1")
        writer.deleteFile("photo", "Backup/a.jpg")
        assertFalse(fs.has("photo/Backup/a.jpg"))
        val before = fs.calls.size
        writer.deleteFile("photo", "Backup/missing.jpg")
        assertFalse(fs.calls.drop(before).any { it.startsWith("DELETE:") })
    }

    @Test
    fun `deleteFile 空路径抛错 删除后仍存在抛无权限`() {
        assertEquals("路径为空", runCatching { writer.deleteFile("photo", " / ") }.exceptionOrNull()?.message)
        fs.putFile("photo/Backup/a.jpg", "1")
        fs.ignoreDelete = { true }
        val e = runCatching { writer.deleteFile("photo", "Backup/a.jpg") }.exceptionOrNull()
        assertEquals("删除失败，可能没有权限", e?.message)
    }

    @Test
    fun `moveFile 自动创建目标目录并复核结果`() {
        fs.putFile("photo/a/b.jpg", "data")
        writer.moveFile("photo", "a/b.jpg", "recycle/2026/b.jpg")
        assertFalse(fs.has("photo/a/b.jpg"))
        assertEquals("data", fs.textOf("photo/recycle/2026/b.jpg"))
    }

    @Test
    fun `moveFile 参数与源文件校验`() {
        fs.putFile("photo/a/b.jpg", "data")
        assertEquals("路径为空", runCatching { writer.moveFile("photo", "", "x") }.exceptionOrNull()?.message)
        assertEquals(
            "源与目标相同",
            runCatching { writer.moveFile("photo", "a/b.jpg", "A/B.JPG") }.exceptionOrNull()?.message,
        )
        assertEquals(
            "源文件不存在：a/missing.jpg",
            runCatching { writer.moveFile("photo", "a/missing.jpg", "x/y.jpg") }.exceptionOrNull()?.message,
        )
    }

    @Test
    fun `moveFile 改名未生效时报告移动失败`() {
        fs.putFile("photo/a/b.jpg", "data")
        fs.ignoreRename = { _, _ -> true }
        val e = runCatching { writer.moveFile("photo", "a/b.jpg", "c/b.jpg") }.exceptionOrNull()
        assertEquals("移动失败，可能没有权限：a/b.jpg", e?.message)
        assertTrue(fs.has("photo/a/b.jpg"))
    }

    @Test
    fun `deleteTree 递归删除目录与内容`() {
        fs.putFile("photo/.photobak-recycle/2026/a.jpg", "1")
        fs.putFile("photo/.photobak-recycle/2026/sub/b.jpg", "2")
        writer.deleteTree("photo", ".photobak-recycle")
        assertFalse(fs.has("photo/.photobak-recycle"))
        assertFalse(fs.has("photo/.photobak-recycle/2026/a.jpg"))
        assertFalse(fs.has("photo/.photobak-recycle/2026/sub/b.jpg"))
        // 不存在时为空操作
        writer.deleteTree("photo", ".photobak-recycle")
    }

    @Test
    fun `deleteTree 拒绝空路径且删除未生效时报错`() {
        assertEquals(
            "不能删除共享根目录",
            runCatching { writer.deleteTree("photo", " / ") }.exceptionOrNull()?.message,
        )
        fs.putFile("photo/recycle/a.jpg", "1")
        fs.ignoreDelete = { true }
        val e = runCatching { writer.deleteTree("photo", "recycle") }.exceptionOrNull()
        assertEquals("目录删除失败：recycle", e?.message)
    }

    @Test
    fun `cleanupStaleParts 只删除过期的本应用临时文件`() {
        val now = 10_000_000L
        val maxAge = 1_000L
        fs.putFile("photo/Backup/.photobak-old1.part", "x", lastModified = 1_000L)
        fs.putFile("photo/Backup/.photobak-new1.part", "x", lastModified = 9_999_950L)
        fs.putFile("photo/Backup/.photobak-zero.part", "x", lastModified = 0L)
        fs.putFile("photo/Backup/normal.part", "x", lastModified = 1_000L)

        val removed = writer.cleanupStaleParts("photo", "Backup", maxAge, now)

        assertEquals(1, removed)
        assertFalse(fs.has("photo/Backup/.photobak-old1.part"))
        assertTrue(fs.has("photo/Backup/.photobak-new1.part"))
        assertTrue(fs.has("photo/Backup/.photobak-zero.part"))
        assertTrue(fs.has("photo/Backup/normal.part"))
    }

    @Test
    fun `cleanupStaleParts 目录不存在或列目录失败返回 0`() {
        fs.putDir("photo")
        assertEquals(0, writer.cleanupStaleParts("photo", "missing", 1_000L, 10_000_000L))
        fs.putDir("photo/Backup")
        fs.fail(FakeSmbFs.Op.LIST) { it == "photo/Backup" }
        assertEquals(0, writer.cleanupStaleParts("photo", "Backup", 1_000L, 10_000_000L))
    }

    @Test
    fun `deleteEmptyDir 只删空目录`() {
        fs.putDir("photo/Empty")
        writer.deleteEmptyDir("photo", "Empty")
        assertFalse(fs.has("photo/Empty"))

        fs.putFile("photo/Full/a.jpg", "1")
        assertEquals(
            "目录非空，请先清理内容",
            runCatching { writer.deleteEmptyDir("photo", "Full") }.exceptionOrNull()?.message,
        )
        assertEquals(
            "目录不存在",
            runCatching { writer.deleteEmptyDir("photo", "Nope") }.exceptionOrNull()?.message,
        )
        assertEquals(
            "不能删除共享根目录",
            runCatching { writer.deleteEmptyDir("photo", "") }.exceptionOrNull()?.message,
        )
    }

    @Test
    fun `deleteEmptyDir 删除未生效时报告无权限`() {
        fs.putDir("photo/Empty")
        fs.ignoreDelete = { true }
        val e = runCatching { writer.deleteEmptyDir("photo", "Empty") }.exceptionOrNull()
        assertEquals("删除失败，可能没有权限", e?.message)
    }

    // ---------- 创建目录 ----------

    @Test
    fun `createDir 创建多级目录并返回规范化路径`() {
        fs.putDir("photo")
        val created = writer.createDir("photo", " A/B/C ")
        assertEquals("A/B/C", created)
        assertTrue(fs.has("photo/A/B/C"))

        val before = fs.calls.count { it == "MKDIRS:photo/A/B/C" }
        writer.createDir("photo", "A/B/C")
        assertEquals("已存在目录不该重复创建", before, fs.calls.count { it == "MKDIRS:photo/A/B/C" })
    }

    @Test
    fun `createDir 拒绝空名称与反斜杠`() {
        assertEquals("目录名不能为空", runCatching { writer.createDir("photo", "  ") }.exceptionOrNull()?.message)
        assertEquals(
            "目录名不能包含反斜杠",
            runCatching { writer.createDir("photo", "a\\b") }.exceptionOrNull()?.message,
        )
    }
}
