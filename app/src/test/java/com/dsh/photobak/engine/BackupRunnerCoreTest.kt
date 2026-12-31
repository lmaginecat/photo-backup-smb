package com.dsh.photobak.engine

import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.Layout
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.smb.UploadResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

/** 引擎主流程（预检/扫描/增量/全量/历史与收尾/切片/节流/清理/错误路径）。 */
class BackupRunnerCoreTest {

    private val a = ef("a.jpg", 100L)
    private val b = ef("b.jpg", 200L)

    @Test
    fun `首次备份上传全部并写入索引历史与明细`() = runBlocking {
        val h = EngineHarness(profile = EngineHarness.defaultProfile().copy(parallelUpload = false))
        h.files = listOf(a, b)
        val out = h.run()

        assertTrue(out.ok)
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(2, out.uploaded)
        assertEquals(0, out.failed)
        assertEquals(0, out.skipped)
        assertEquals(0, out.remaining)
        assertEquals("上传 2 项", out.message)
        assertFalse(out.aborted)

        assertEquals(2, h.smb.uploads.size)
        assertEquals(1, h.smbFactoryCalls)
        assertEquals("photo", h.smb.uploads[0].share)
        assertEquals("Backup/Camera", h.smb.uploads[0].remoteBase)
        assertEquals(ConflictPolicy.SKIP, h.smb.uploads[0].policy)

        assertEquals("sha-a.jpg", h.index.entries[a.indexKey])
        assertEquals("sha-b.jpg", h.index.entries[b.indexKey])
        assertTrue(h.index.flushCount >= 1)

        // 开跑先落「进行中」记录，收尾原地更新为终态
        assertEquals(1, h.history.added.size)
        assertEquals(BackupStatus.RUNNING, h.history.added[0].status)
        assertEquals(1, h.history.updated.size)
        val rec = h.history.updated[0]
        assertEquals(BackupStatus.SUCCESS, rec.status)
        assertEquals(2, rec.uploaded)
        assertEquals(2, rec.scanned)
        assertEquals(300L, rec.bytes)
        assertEquals(0, rec.remaining)
        assertEquals("相机", rec.profileName)
        assertEquals("手动", rec.trigger)
        assertEquals("p1", h.tracker.lastStart?.first)
        assertEquals("相机", h.tracker.lastStart?.second)
        assertEquals(1, h.tracker.starts)
        assertEquals(1, h.tracker.finishes)
        assertEquals(1, h.finishedCount)

        assertEquals(1, h.fileLogs.batches.size)
        assertEquals(listOf(FileAction.UPLOADED, FileAction.UPLOADED), h.fileLogs.all.map { it.action })
        assertEquals("Backup/Camera/a.jpg", h.fileLogs.all[0].remotePath)

        assertTrue(h.hasLog("开始备份「相机」（触发：手动）"))
        assertTrue(h.hasLog("扫描 2 项，待备份 2 项"))
        assertTrue(h.hasLog("✓ Backup/Camera/a.jpg（100 B）"))
        assertEquals(2, h.progress.size)
        assertEquals("a.jpg", h.progress[0].name)
    }

    @Test
    fun `第二轮无新文件自动模式不写历史只做远端校验`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a, b)
        h.index = FakeIndex(mapOf(a.indexKey to "sha", b.indexKey to "sha"))
        val out = h.run(checkTriggerConditions = true)

        assertTrue(out.ok)
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(0, out.uploaded)
        assertEquals("无新文件，已是最新状态", out.message)
        assertTrue(h.smb.uploads.isEmpty())
        assertTrue(h.history.all.isEmpty())
        // 有索引记录时会为了远端对账建一次连接，但不产生任何上传/写盘
        assertEquals(1, h.smbFactoryCalls)
        assertEquals(1, h.smb.resolveShareCalls)
        assertTrue(h.hasLog("扫描 2 项，待备份 0 项"))
        assertEquals(1, h.tracker.finishes)
    }

    @Test
    fun `无新文件手动执行写一条历史`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.index = FakeIndex(mapOf(a.indexKey to "sha"))
        val out = h.run(checkTriggerConditions = false)

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, h.history.added.size)
        assertEquals("无新文件，已是最新状态", h.history.added[0].message)
        assertEquals(1, h.history.added[0].scanned)
        assertTrue(h.history.updated.isEmpty())
    }

    @Test
    fun `全量模式忽略索引重传`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.index = FakeIndex(mapOf(a.indexKey to "sha"))
        val out = h.run(forceAll = true)

        assertEquals(1, out.uploaded)
        assertEquals("上传 1 项", out.message)
        assertEquals(1, h.smb.uploads.size)
        assertTrue(h.history.last!!.fullScan)
        assertTrue(h.hasLog("开始备份「相机」（触发：手动，全量）"))
        assertTrue(h.hasLog("扫描 1 项，待备份 1 项（全量模式，忽略增量索引）"))
    }

    @Test
    fun `相册配置不完整时跳过并给出可操作提示`() = runBlocking {
        val h = EngineHarness(profile = EngineHarness.defaultProfile().copy(albumId = 0L))
        val out = h.run()

        assertEquals(BackupStatus.SKIPPED, out.status)
        assertFalse(out.ok)
        assertEquals("任务配置不完整：请先选择要备份的相册", out.message)
        assertEquals(0, h.scanCalls)
        assertEquals(BackupStatus.SKIPPED, h.history.added.single().status)
    }

    @Test
    fun `目录配置不完整时跳过`() = runBlocking {
        val h = EngineHarness(
            profile = EngineHarness.defaultProfile().copy(sourceKind = SourceKind.FOLDER, sourceTreeUri = "")
        )
        val out = h.run()
        assertEquals(BackupStatus.SKIPPED, out.status)
        assertEquals("任务配置不完整：请先选择源目录", out.message)
    }

    @Test
    fun `连接信息不完整时失败`() = runBlocking {
        val h = EngineHarness(connection = SmbConnection(host = "", share = "", user = ""))
        val out = h.run()
        assertEquals(BackupStatus.FAILED, out.status)
        assertFalse(out.ok)
        assertEquals("连接信息不完整：服务器、共享名、用户名不能为空", out.message)
        assertEquals(0, h.scanCalls)
    }

    @Test
    fun `触发条件拦截时跳过`() = runBlocking {
        val h = EngineHarness()
        h.conditionBlock = "已跳过：当前不是 Wi-Fi 网络"
        val out = h.run(checkTriggerConditions = true)
        assertEquals(BackupStatus.SKIPPED, out.status)
        assertEquals("已跳过：当前不是 Wi-Fi 网络", out.message)
        assertEquals(0, h.scanCalls)
        assertFalse(h.hasLog("本次忽略触发条件"))
    }

    @Test
    fun `手动执行忽略触发条件并记日志`() = runBlocking {
        val h = EngineHarness()
        h.conditionBlock = "已跳过：当前未充电"
        h.files = listOf(a)
        val out = h.run(checkTriggerConditions = false)
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, out.uploaded)
        assertTrue(h.hasLog("手动执行：已跳过：当前未充电（本次忽略触发条件）"))
    }

    @Test
    fun `相册不存在时失败`() = runBlocking {
        val h = EngineHarness()
        h.files = emptyList()
        h.albumExists = false
        val out = h.run()
        assertEquals(BackupStatus.FAILED, out.status)
        assertEquals("相册「Camera」不存在或无法访问，请重新选择相册", out.message)
    }

    @Test
    fun `源目录为空时跳过`() = runBlocking {
        val h = EngineHarness(
            profile = EngineHarness.defaultProfile().copy(
                sourceKind = SourceKind.FOLDER, sourceTreeUri = "content://tree/x", includeVideos = true
            )
        )
        h.files = emptyList()
        val out = h.run()
        assertEquals(BackupStatus.SKIPPED, out.status)
        assertEquals("源目录内没有可备份的图片/视频", out.message)
    }

    @Test
    fun `相册为空且不含视频时提示图片`() = runBlocking {
        val h = EngineHarness()
        h.files = emptyList()
        h.albumExists = true
        val out = h.run()
        assertEquals(BackupStatus.SKIPPED, out.status)
        assertEquals("相册内没有可备份的图片", out.message)
    }

    @Test
    fun `扫描抛安全异常时提示授权`() = runBlocking {
        val h = EngineHarness()
        h.scanError = SecurityException("READ_MEDIA_IMAGES")
        val out = h.run()
        assertEquals(BackupStatus.FAILED, out.status)
        assertEquals("缺少读取相册权限，请在系统设置里授权后重试，或改用「选择目录」", out.message)
        assertEquals(BackupStatus.FAILED, h.history.last?.status)
    }

    @Test
    fun `扫描抛未知异常时失败并记详情`() = runBlocking {
        val h = EngineHarness()
        h.scanError = IllegalStateException("boom")
        val out = h.run()
        assertEquals(BackupStatus.FAILED, out.status)
        assertTrue(out.message.startsWith("备份失败："))
        assertTrue(h.hasLog("备份失败详情："))
    }

    @Test
    fun `上传返回失败计入failed且不写索引`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.smb.uploadAction = { UploadResult(FileAction.FAILED, "Backup/Camera/a.jpg", message = "磁盘已满") }
        val out = h.run()

        assertEquals(BackupStatus.FAILED, out.status)
        assertFalse(out.ok)
        assertEquals(1, out.failed)
        assertEquals(0, out.uploaded)
        assertEquals("没有新上传，失败 1 项", out.message)
        assertTrue(h.index.entries.isEmpty())
        assertEquals(FileAction.FAILED, h.fileLogs.all.single().action)
        assertEquals("磁盘已满", h.fileLogs.all.single().message)
    }

    @Test
    fun `部分失败状态为PARTIAL`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a, b)
        h.smb.uploadAction = { call ->
            if (call.file.displayName == "a.jpg") {
                UploadResult(FileAction.FAILED, "Backup/Camera/a.jpg", message = "坏了")
            } else {
                FakeEngineSmb.defaultUpload(call)
            }
        }
        val out = h.run()

        assertEquals(BackupStatus.PARTIAL, out.status)
        assertTrue(out.ok)
        assertEquals(1, out.uploaded)
        assertEquals(1, out.failed)
        assertEquals("上传 1 项，失败 1 项", out.message)
        assertNull(h.index.entries[a.indexKey])
        assertEquals("sha-b.jpg", h.index.entries[b.indexKey])
    }

    @Test
    fun `上传被跳过也写索引与明细`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.smb.uploadAction = { UploadResult(FileAction.SKIPPED, "Backup/Camera/a.jpg", message = "远端已存在") }
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, out.skipped)
        assertEquals("没有新上传，跳过 1 项", out.message)
        assertNotNull(h.index.entries[a.indexKey])
        val log = h.fileLogs.all.single()
        assertEquals(FileAction.SKIPPED, log.action)
        assertEquals("远端已存在", log.message)
        assertTrue(h.hasLog("– a.jpg：远端已存在"))
    }

    @Test
    fun `上传异常按次数重试后成功`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        var attempts = 0
        h.smb.uploadAction = { call ->
            attempts++
            if (attempts < 3) throw IOException("boom-$attempts")
            FakeEngineSmb.defaultUpload(call)
        }
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, out.uploaded)
        assertEquals(3, h.smb.uploads.size)
        assertEquals(listOf(600L, 1200L), h.delays)
        assertTrue(h.hasLog("重试 1/2："))
        assertTrue(h.hasLog("重试 2/2："))
    }

    @Test
    fun `重试耗尽后计失败且不再尝试`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.smb.uploadAction = { throw IOException("always") }
        val out = h.run()

        assertEquals(BackupStatus.FAILED, out.status)
        assertEquals(1, out.failed)
        assertEquals(3, h.smb.uploads.size)
        assertEquals(listOf(600L, 1200L), h.delays)
        assertTrue(h.hasLog("✗ a.jpg："))
        assertTrue(h.fileLogs.all.single().action == FileAction.FAILED)
    }

    @Test
    fun `retryCount为0时只尝试一次`() = runBlocking {
        val h = EngineHarness(profile = EngineHarness.defaultProfile().copy(retryCount = 0))
        h.files = listOf(a)
        h.smb.uploadAction = { throw IOException("always") }
        val out = h.run()
        assertEquals(1, h.smb.uploads.size)
        assertEquals(1, out.failed)
        assertTrue(h.delays.isEmpty())
    }

    @Test
    fun `上传抛Error也计失败不崩`() = runBlocking {
        val h = EngineHarness(profile = EngineHarness.defaultProfile().copy(retryCount = 0))
        h.files = listOf(a)
        h.smb.uploadAction = { throw AssertionError("init failed") }
        val out = h.run()
        assertEquals(BackupStatus.FAILED, out.status)
        assertEquals(1, out.failed)
        assertEquals(1, h.smb.uploads.size)
    }

    @Test
    fun `取消时历史记任务已取消并继续抛出`() {
        val h = EngineHarness()
        h.files = listOf(a)
        h.smb.uploadAction = { throw CancellationException("cancelled") }
        try {
            runBlocking { h.run() }
            fail("应向上抛出 CancellationException")
        } catch (expected: CancellationException) {
            // 预期
        }
        val rec = h.history.updated.last()
        assertEquals(BackupStatus.SKIPPED, rec.status)
        assertEquals("任务已取消", rec.message)
    }

    @Test
    fun `单次上限切片并正确计算remaining`() = runBlocking {
        val h = EngineHarness(profile = EngineHarness.defaultProfile().copy(maxPerRun = 2, parallelUpload = false))
        h.files = listOf(ef("1.jpg"), ef("2.jpg"), ef("3.jpg"), ef("4.jpg"), ef("5.jpg"))
        val out = h.run()

        assertEquals(2, out.uploaded)
        assertEquals(3, out.remaining)
        assertEquals("上传 2 项，剩余 3 项待下次", out.message)
        assertEquals(2, h.smb.uploads.size)
        assertEquals(3, h.history.last?.remaining)
        assertEquals(5, h.history.last?.scanned)
    }

    @Test
    fun `全量模式不受单次上限切片`() = runBlocking {
        val h = EngineHarness(profile = EngineHarness.defaultProfile().copy(maxPerRun = 2, parallelUpload = false))
        h.files = listOf(ef("1.jpg"), ef("2.jpg"), ef("3.jpg"), ef("4.jpg"), ef("5.jpg"))
        val out = h.run(forceAll = true)
        assertEquals(5, out.uploaded)
        assertEquals(0, out.remaining)
        assertEquals(5, h.smb.uploads.size)
    }

    @Test
    fun `任务执行期间被编辑时记日志`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.profileLookup = { id -> EngineHarness.defaultProfile().copy(id = id, name = "相机2", remoteDir = "Backup/New") }
        val out = h.run()
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertTrue(h.hasLog("任务「相机2」的配置在本次执行期间被修改；本次按开始时的配置完成，修改在下次执行生效"))
        // 按开始时配置上传
        assertEquals("Backup/Camera", h.smb.uploads[0].remoteBase)
    }

    @Test
    fun `任务执行期间被删除时记日志`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.profileLookup = { null }
        val out = h.run()
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertTrue(h.hasLog("任务「相机」已在本次执行期间被删除；本次执行未被中断，结果仍保留在历史记录中"))
    }

    @Test
    fun `历史与明细写入失败不影响上传结果`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.history.addError = IOException("disk")
        h.history.updateError = IOException("disk")
        h.fileLogs.error = IOException("fldisk")
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, out.uploaded)
        assertTrue(h.hasLog("历史记录写入失败：IOException disk"))
        assertTrue(h.hasLog("历史记录更新失败：IOException disk"))
        assertTrue(h.hasLog("逐文件明细写入失败：IOException fldisk"))
    }

    @Test
    fun `索引落盘失败只记日志`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.index.flushError = IOException("idxdisk")
        val out = h.run()
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, out.uploaded)
        assertTrue(h.hasLog("增量索引写入失败：IOException idxdisk"))
    }

    @Test
    fun `索引落盘按5秒节流且收尾兜底flush`() = runBlocking {
        val h = EngineHarness(profile = EngineHarness.defaultProfile().copy(parallelUpload = false))
        h.files = (1..7).map { ef("$it.jpg", 10L) }
        h.smb.uploadAction = { call ->
            h.now += 1_000L
            FakeEngineSmb.defaultUpload(call)
        }
        val out = h.run()
        assertEquals(7, out.uploaded)
        // 第 1 次上传后立即 flush；第 6 次时距上次满 5 秒再 flush；收尾兜底 flush 一次
        assertEquals(3, h.index.flushCount)
    }

    @Test
    fun `覆盖策略与分层布局透传给上传`() = runBlocking {
        val h = EngineHarness(
            profile = EngineHarness.defaultProfile().copy(
                conflict = ConflictPolicy.OVERWRITE,
                layout = Layout.YEAR_MONTH,
            )
        )
        h.files = listOf(a)

        val out = h.run()

        assertTrue(out.ok)
        assertEquals(1, h.smb.uploads.size)
        assertEquals(ConflictPolicy.OVERWRITE, h.smb.uploads[0].policy)
        assertEquals(Layout.YEAR_MONTH, h.smb.uploads[0].layout)
        assertEquals("Backup/Camera", h.smb.uploads[0].remoteBase)
    }

    @Test
    fun `重命名策略透传给上传`() = runBlocking {
        val h = EngineHarness(
            profile = EngineHarness.defaultProfile().copy(conflict = ConflictPolicy.RENAME)
        )
        h.files = listOf(a)

        val out = h.run()

        assertTrue(out.ok)
        assertEquals(1, h.smb.uploads.size)
        assertEquals(ConflictPolicy.RENAME, h.smb.uploads[0].policy)
        assertEquals(Layout.FLAT, h.smb.uploads[0].layout)
    }

    @Test
    fun `过期part每目录每轮只清一次并记日志`() = runBlocking {
        val h = EngineHarness(profile = EngineHarness.defaultProfile().copy(parallelUpload = false))
        h.files = listOf(a, b)
        var seenAge = -1L
        h.smb.cleanupFn = { _, age, _ ->
            seenAge = age
            2
        }
        val out = h.run()
        assertEquals(2, out.uploaded)
        assertEquals(listOf("Backup/Camera"), h.smb.cleanupDirs)
        assertEquals(BackupRunner.STALE_PART_AGE_MS, seenAge)
        assertTrue(h.hasLog("已清理 2 个超过 7 天的残留 .part 临时文件（Backup/Camera）"))
    }

    @Test
    fun `分层布局下每个子目录各清一次part`() = runBlocking {
        val h = EngineHarness(
            profile = EngineHarness.defaultProfile().copy(parallelUpload = false, layout = Layout.YEAR_MONTH)
        )
        val jan = LocalDate.of(2026, 1, 5).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val feb = LocalDate.of(2026, 2, 5).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        h.files = listOf(ef("x.jpg", 10L, jan), ef("y.jpg", 10L, feb))
        h.run()
        assertEquals(
            listOf("Backup/Camera/2026/01", "Backup/Camera/2026/02"),
            h.smb.cleanupDirs,
        )
    }

    @Test
    fun `共享名解析结果不同时回写并更新记录目标路径`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.smb.resolvedShare = "photo2"
        val out = h.run()
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(listOf("photo2"), h.savedShares)
        assertEquals("photo2", h.smb.uploads[0].share)
        assertEquals("\\\\nas\\photo2\\Backup\\Camera", h.history.last?.targetPath)
        assertTrue(h.history.updated.size >= 2)
    }

    @Test
    fun `进度回调与实时状态写入`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(ef("a.jpg", 500L))
        h.smb.uploadAction = { call ->
            call.onBytes?.invoke(250L)
            h.now += 200L
            call.onBytes?.invoke(500L)
            FakeEngineSmb.defaultUpload(call)
        }
        h.run()
        assertEquals(listOf("1/1|a.jpg|500"), h.tracker.beginFiles)
        assertEquals(listOf(250L, 500L), h.tracker.bytesSeen)
        assertEquals(listOf(0L, 250L, 500L), h.progress.map { it.bytesDone })
        assertEquals("1/1 · 100%：a.jpg", h.progress.last().text())
    }
}
