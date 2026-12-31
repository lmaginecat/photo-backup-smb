package com.dsh.photobak.engine

import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.smb.UploadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 上传流水线：并行波、串行、断点续传、空间预检、停止与暂停（协程挂起 + 阻塞检查点）。 */
class BackupRunnerUploadTest {

    private val a = ef("a.jpg", 1000L)
    private val b = ef("b.jpg", 1000L)
    private val c = ef("c.jpg", 1000L)
    private val d = ef("d.jpg", 1000L)

    private fun serial(h: EngineHarness): EngineHarness {
        h.profile = h.profile.copy(parallelUpload = false)
        return h
    }

    @Test
    fun `小文件连续凑波最多三路并行`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a, b, c, d)
        val gate = CountDownLatch(3)
        h.smb.uploadAction = { call ->
            if (call.order < 3) {
                gate.countDown()
                gate.await(2, TimeUnit.SECONDS)
            }
            call.onBytes?.invoke(call.file.size)
            FakeEngineSmb.defaultUpload(call)
        }
        val out = h.run()

        assertEquals(4, out.uploaded)
        assertEquals(3, h.smb.maxActive.get())
        assertEquals("1/4|并行 3 项：a.jpg、b.jpg、c.jpg|0/3000|reset", h.tracker.parallels.first())
        assertTrue(h.tracker.parallels.any { it.endsWith("|tick") })
        // 第 4 个文件凑不成波，退回串行
        assertEquals(listOf("4/4|d.jpg|1000"), h.tracker.beginFiles)
        assertEquals(4, h.fileLogs.all.count { it.action == FileAction.UPLOADED })
    }

    @Test
    fun `关闭并行时全部串行`() = runBlocking {
        val h = EngineHarness()
        h.profile = h.profile.copy(parallelUpload = false)
        h.files = listOf(a, b, c, d)
        h.smb.uploadDelayMs = 10
        val out = h.run()

        assertEquals(4, out.uploaded)
        assertEquals(1, h.smb.maxActive.get())
        assertTrue(h.tracker.parallels.isEmpty())
        assertEquals(4, h.tracker.beginFiles.size)
        assertEquals("1/4|a.jpg|1000", h.tracker.beginFiles.first())
    }

    @Test
    fun `大文件不进并行波且小文件保持原顺序`() = runBlocking {
        val h = EngineHarness()
        val big = ef("big.mp4", 60L * 1024 * 1024)
        h.files = listOf(ef("s1.jpg", 1000L), big, ef("s2.jpg", 1000L), ef("s3.jpg", 1000L))
        h.smb.uploadDelayMs = 60
        val out = h.run()

        assertEquals(4, out.uploaded)
        assertEquals(2, h.smb.maxActive.get())
        assertEquals(
            listOf("1/4|s1.jpg|1000", "2/4|big.mp4|${60L * 1024 * 1024}"),
            h.tracker.beginFiles,
        )
        assertTrue(h.tracker.parallels.first().startsWith("3/4|并行 2 项：s2.jpg、s3.jpg|0/2000|reset"))
        assertTrue(h.hasLog("本轮处理 4 项，共 ${com.dsh.photobak.util.Formats.size(60L * 1024 * 1024 + 3000)}"))
        assertTrue(h.hasLog("（小文件最多 3 路并行）"))
    }

    @Test
    fun `并行开关关闭时不提示小文件并行`() = runBlocking {
        val h = serial(EngineHarness())
        h.files = listOf(a, b)
        val out = h.run()
        assertEquals(2, out.uploaded)
        assertTrue(h.hasLog("本轮处理 2 项，共 2 KB"))
        assertFalse(h.hasLog("小文件最多"))
    }

    @Test
    fun `断点续传计入bytes与续传统计日志`() = runBlocking {
        val h = serial(EngineHarness())
        val f = ef("video.mp4", 500L)
        h.files = listOf(f)
        h.smb.uploadAction = { _ ->
            UploadResult(
                action = FileAction.UPLOADED,
                remotePath = "Backup/Camera/video.mp4",
                sha256 = "sha-v",
                resumedFrom = 40L,
            )
        }
        val out = h.run()

        assertEquals(1, out.uploaded)
        assertEquals(500L, h.history.last?.bytes)
        assertTrue(h.hasLog("✓ Backup/Camera/video.mp4（500 B），断点续传 40 B"))
        assertTrue(h.hasLog("断点续传：1 个文件共续传 40 B"))
    }

    @Test
    fun `空间预检充足时继续上传并报告剩余`() = runBlocking {
        val h = serial(EngineHarness())
        h.files = listOf(a, b)
        h.smb.availableBytesValue = 1024L * 1024 * 1024
        val out = h.run()

        assertEquals(2, out.uploaded)
        assertEquals("上传 2 项，远端剩余 1.00 GB", out.message)
        assertTrue(h.hasLog("空间预检：远端剩余 1.00 GB，本批需要 2 KB，空间充足"))
    }

    @Test
    fun `空间不足的文件标为待下次其余正常上传`() = runBlocking {
        val h = serial(EngineHarness())
        val f1 = ef("f1.jpg", 1L * 1024 * 1024)
        val f2 = ef("f2.jpg", 2L * 1024 * 1024)
        val f3 = ef("f3.jpg", 5L * 1024 * 1024)
        h.files = listOf(f1, f2, f3)
        h.smb.availableBytesValue = 15L * 1024 * 1024
        val out = h.run()

        assertEquals(2, out.uploaded)
        assertEquals(1, out.deferred)
        assertEquals(1, out.remaining)
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals("上传 2 项，空间不足 1 项留待下次，剩余 1 项待下次", out.message)
        assertEquals(listOf("f1.jpg", "f2.jpg"), h.smb.uploads.map { it.file.displayName })
        assertNotNull(h.index.entries[f1.indexKey])
        assertNotNull(h.index.entries[f2.indexKey])
        assertNull(h.index.entries[f3.indexKey])
        val deferred = h.fileLogs.all.single { it.action == FileAction.DEFERRED }
        assertEquals("f3.jpg", deferred.name)
        assertEquals("f3.jpg", deferred.remotePath)
        assertEquals("空间不足，待下次（远端剩余 15.0 MB）", deferred.message)
        assertTrue(h.hasLog("空间预检：远端剩余 15.0 MB，1 项因空间不足留待下次"))
    }

    @Test
    fun `全部空间不足时归为已跳过`() = runBlocking {
        val h = serial(EngineHarness())
        h.files = listOf(ef("big.jpg", 6L * 1024 * 1024))
        h.smb.availableBytesValue = 15L * 1024 * 1024
        val out = h.run()

        assertEquals(BackupStatus.SKIPPED, out.status)
        assertFalse(out.ok)
        assertEquals(0, out.uploaded)
        assertEquals(1, out.deferred)
        assertEquals(1, out.remaining)
        assertEquals("空间不足，未上传，空间不足 1 项留待下次，剩余 1 项待下次", out.message)
        assertTrue(h.smb.uploads.isEmpty())
        assertEquals(FileAction.DEFERRED, h.fileLogs.all.single().action)
        assertEquals(BackupStatus.SKIPPED, h.history.last?.status)
    }

    @Test
    fun `服务器不提供剩余空间或查询失败时跳过预检`() = runBlocking {
        for (mode in 0..2) {
            val h = serial(EngineHarness())
            h.files = listOf(a, b)
            when (mode) {
                0 -> h.smb.availableBytesValue = null
                1 -> h.smb.availableBytesValue = 0L
                else -> h.smb.availableBytesError = IOException("not supported")
            }
            val out = h.run()
            assertEquals(2, out.uploaded)
            assertFalse(h.hasLog("空间预检"))
            assertEquals("上传 2 项", out.message)
        }
    }

    @Test
    fun `串行上传中途停止保留已传并报告剩余`() = runBlocking {
        val h = serial(EngineHarness())
        h.files = listOf(a, b, c)
        h.smb.uploadAction = { call ->
            if (call.file.displayName == "b.jpg") {
                h.control.abort()
                call.checkpoint?.invoke()
            }
            FakeEngineSmb.defaultUpload(call)
        }
        val out = h.run()

        assertTrue(out.aborted)
        assertEquals(BackupStatus.SKIPPED, out.status)
        assertFalse(out.ok)
        assertEquals(1, out.uploaded)
        assertEquals(2, out.remaining)
        assertEquals("已手动停止：已上传 1 项，剩余 2 项待下次", out.message)
        assertEquals(2, h.smb.uploads.size)
        assertEquals(setOf(a.indexKey), h.index.entries.keys)
        assertEquals("已手动停止：已上传 1 项，剩余 2 项待下次", h.history.last?.message)
        assertEquals(BackupStatus.SKIPPED, h.history.last?.status)
        assertTrue(h.hasLog("备份已停止：已上传 1 项，剩余 2 项留待下次"))
    }

    @Test
    fun `并行波内停止时未中止成员的结果照常落账`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a, b, c)
        h.smb.uploadAction = { call ->
            if (call.file.displayName == "b.jpg") {
                h.control.abort()
                call.checkpoint?.invoke()
            }
            FakeEngineSmb.defaultUpload(call)
        }
        val out = h.run()

        assertTrue(out.aborted)
        assertEquals(2, out.uploaded)
        assertEquals(1, out.remaining)
        assertEquals("已手动停止：已上传 2 项，剩余 1 项待下次", out.message)
        assertEquals(3, h.smb.uploads.size)
        assertEquals(setOf(a.indexKey, c.indexKey), h.index.entries.keys)
    }

    @Test
    fun `扫描后暂停挂起不推进恢复后完成`() = runBlocking {
        val h = serial(EngineHarness())
        h.files = listOf(a)
        h.control.pause()
        var outcome: EngineOutcome? = null
        val job = launch(Dispatchers.Default) { outcome = h.run() }

        withTimeout(2_000) { while (h.scanCalls == 0) delay(10) }
        delay(150)
        assertTrue("暂停期间不应结束", job.isActive)
        assertEquals(0, h.indexFactoryCalls)
        assertTrue(h.smb.uploads.isEmpty())

        h.control.resume()
        withTimeout(2_000) { job.join() }
        assertEquals(1, outcome!!.uploaded)
        assertEquals(BackupStatus.SUCCESS, outcome!!.status)
    }

    @Test
    fun `上传中暂停阻塞在检查点恢复后继续完成`() = runBlocking {
        val h = serial(EngineHarness())
        h.files = listOf(a)
        h.smb.uploadAction = { call ->
            call.onBytes?.invoke(100L)
            h.control.pause()
            call.checkpoint?.invoke()
            FakeEngineSmb.defaultUpload(call)
        }
        var outcome: EngineOutcome? = null
        val job = launch(Dispatchers.Default) { outcome = h.run() }

        withTimeout(2_000) { while (h.smb.uploads.isEmpty()) delay(10) }
        delay(150)
        assertTrue("暂停期间应停在检查点", job.isActive)

        h.control.resume()
        withTimeout(2_000) { job.join() }
        assertEquals(1, outcome!!.uploaded)
        assertEquals(0, outcome!!.failed)
        assertEquals(BackupStatus.SUCCESS, outcome!!.status)
    }

    @Test
    fun `停止后剩余文件不再开始`() = runBlocking {
        val h = serial(EngineHarness())
        h.files = listOf(a, b, c)
        h.smb.uploadAction = { call ->
            if (call.file.displayName == "a.jpg") {
                h.control.abort()
                call.checkpoint?.invoke()
            }
            FakeEngineSmb.defaultUpload(call)
        }
        val out = h.run()
        assertTrue(out.aborted)
        assertEquals(0, out.uploaded)
        assertEquals(3, out.remaining)
        assertEquals("已手动停止：未上传新文件，剩余 3 项待下次", out.message)
        assertEquals(1, h.smb.uploads.size)
        assertTrue(h.index.entries.isEmpty())
    }

    @Test
    fun `重试耗尽后结果为失败并保留等待记录`() = runBlocking {
        val h = serial(EngineHarness())
        h.files = listOf(a)
        h.profile = h.profile.copy(retryCount = 2)
        h.smb.uploadAction = { throw IOException("net") }
        val out = h.run()
        assertEquals(3, h.smb.uploads.size)
        assertEquals(listOf(600L, 1200L), h.delays)
        assertEquals(1, out.failed)
        assertEquals(BackupStatus.FAILED, out.status)
        assertEquals(FileAction.FAILED, h.fileLogs.all.single().action)
    }
}
