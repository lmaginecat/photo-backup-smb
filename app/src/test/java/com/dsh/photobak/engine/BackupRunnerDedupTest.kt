package com.dsh.photobak.engine

import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.Layout
import com.dsh.photobak.smb.RemoteFile
import com.dsh.photobak.smb.RemoteScan
import com.dsh.photobak.smb.SmbEntry
import com.dsh.photobak.util.RecycleBin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

/** 跨目录去重执行器：回收站/永久删除、安全闸、刚上传跳过、台账失败披露、回收站清理。 */
class BackupRunnerDedupTest {

    private fun dedupProfile() = EngineHarness.defaultProfile().copy(dedup = true, parallelUpload = false)

    /** 已索引的 1 个源文件 → 本轮「无新文件」，正好走 dedupOnce 分支。 */
    private fun harness(profile: com.dsh.photobak.data.BackupProfile = dedupProfile()): EngineHarness {
        val h = EngineHarness(profile)
        val keep = ef("keep.jpg", 10L)
        h.files = listOf(keep)
        h.index = FakeIndex(mapOf(keep.indexKey to "sha"))
        return h
    }

    private fun dupScan(): RemoteScan = RemoteScan(
        files = listOf(
            RemoteFile("Backup/Camera/dup.jpg", 100L, createdAt = 2_000L, modifiedAt = 2_000L),
            RemoteFile("Backup/Other/dup.jpg", 100L, createdAt = 1_000L, modifiedAt = 1_000L),
        ),
        dirs = 2,
        failedDirs = 0,
        truncated = false,
    )

    /** 20 组重复（每组 2 份，跨两个目录），刚好触发去重安全闸（≥20 项）。 */
    private fun twentyGroups(): RemoteScan {
        val files = ArrayList<RemoteFile>()
        for (i in 0 until 20) {
            files += RemoteFile("Backup/Camera/d$i.jpg", 100L, createdAt = 2_000L, modifiedAt = 2_000L)
            files += RemoteFile("Backup/Other/d$i.jpg", 100L, createdAt = 1_000L, modifiedAt = 1_000L)
        }
        return RemoteScan(files, dirs = 2, failedDirs = 0, truncated = false)
    }

    @Test
    fun `去重关闭时不扫描远端`() = runBlocking {
        val h = harness(EngineHarness.defaultProfile().copy(dedup = false))
        h.smb.scanFn = { dupScan() }
        val out = h.run()
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals("无新文件，已是最新状态", out.message)
        assertTrue(h.smb.calls.none { it.startsWith("scan:") })
        assertTrue(h.smb.moved.isEmpty())
    }

    @Test
    fun `去重开启时移入回收站并记台账与明细`() = runBlocking {
        val h = harness()
        h.smb.scanFn = { dupScan() }
        val out = h.run()

        val day = RecycleBin.dayStamp(h.now)
        val dest = ".photobak-recycle/$day/Backup/Other/dup.jpg"
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals("无新文件，已是最新状态；去重清理 1 项重复副本", out.message)
        assertEquals(listOf("Backup/Other/dup.jpg" to dest), h.smb.moved)
        assertTrue(h.smb.deletedPaths.isEmpty())

        val log = h.fileLogs.all.single()
        assertEquals(FileAction.DEDUP, log.action)
        assertEquals(dest, log.remotePath)
        assertEquals("重复文件，已移入回收站；保留 Backup/Camera/dup.jpg", log.message)

        val recorded = h.ledger.recorded.single().single()
        assertEquals("Backup/Other/dup.jpg", recorded.deletedPath)
        assertEquals("Backup/Camera/dup.jpg", recorded.keeperPath)
        assertEquals(100L, recorded.size)
        assertEquals(h.now, recorded.at)

        assertTrue(h.hasLog("去重：比对 Backup（目标目录的上一级）"))
        assertTrue(h.hasLog("去重：扫描 2 个目录、2 个文件，命中 1 组重复"))
        assertTrue(h.hasLog("– 去重移入回收站 Backup/Other/dup.jpg → $dest（保留 Backup/Camera/dup.jpg）"))
        assertTrue(h.hasLog("去重完成：移入回收站 1 项重复副本"))
        assertTrue(h.tracker.phases.contains(RunState.Phase.DEDUP))

        // 自动轮次因去重清理了副本，要写一条历史
        assertEquals(1, h.history.added.size)
        assertEquals(1, h.history.added[0].deduped)
        assertEquals(dest, h.fileLogs.all.single().remotePath)
    }

    @Test
    fun `去重没有可清理项时自动轮不写历史`() = runBlocking {
        val h = harness()
        h.smb.scanFn = { RemoteScan(emptyList(), dirs = 0, failedDirs = 0, truncated = false) }
        val out = h.run()
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals("无新文件，已是最新状态", out.message)
        assertTrue(h.history.all.isEmpty())
        assertTrue(h.hasLog("去重：目录内没有可比对的文件"))
    }

    @Test
    fun `去重扫描有目录读取失败时在日志中说明`() = runBlocking {
        val h = harness()
        h.smb.scanFn = { RemoteScan(emptyList(), dirs = 3, failedDirs = 1, truncated = false) }
        h.run()
        assertTrue(h.hasLog("去重：目录内没有可比对的文件（1 个目录读取失败）"))
    }

    @Test
    fun `关闭回收站时永久删除`() = runBlocking {
        val h = harness(dedupProfile().copy(dedupRecycle = false))
        h.smb.scanFn = { dupScan() }
        val out = h.run()

        assertEquals(listOf("Backup/Other/dup.jpg"), h.smb.deletedPaths)
        assertTrue(h.smb.moved.isEmpty())
        assertEquals("重复文件，已删除；保留 Backup/Camera/dup.jpg", h.fileLogs.all.single().message)
        assertTrue(h.hasLog("– 去重删除 Backup/Other/dup.jpg（保留 Backup/Camera/dup.jpg）"))
        assertTrue(h.hasLog("去重完成：删除 1 项重复副本"))
        assertTrue(out.message.contains("去重清理 1 项重复副本"))
        assertEquals("Backup/Other/dup.jpg", h.ledger.recorded.single().single().deletedPath)
        // 关闭回收站不做回收站清理
        assertTrue(h.smb.listDirsCalls.isEmpty())
    }

    @Test
    fun `回收站目标重名时追加序号`() = runBlocking {
        val h = harness()
        h.smb.scanFn = { dupScan() }
        val day = RecycleBin.dayStamp(h.now)
        val base = ".photobak-recycle/$day/Backup/Other/dup.jpg"
        h.smb.existsFn = { it == base }
        h.run()
        val dest = h.smb.moved.single().second
        assertEquals(".photobak-recycle/$day/Backup/Other/dup-1.jpg", dest)
    }

    @Test
    fun `安全闸拦截时保存待确认且不删除`() = runBlocking {
        val h = harness()
        h.smb.scanFn = { twentyGroups() }
        val out = h.run(checkTriggerConditions = true)

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals("无新文件，已是最新状态；去重待确认 20 项，请到首页确认", out.message)
        assertTrue(h.smb.moved.isEmpty())
        assertTrue(h.smb.deletedPaths.isEmpty())
        assertEquals(listOf("p1" to 20), h.dedupPending.approvalCalls)

        val pending = h.dedupPending.saved.single()
        assertEquals("p1", pending.profileId)
        assertEquals("相机", pending.profileName)
        assertEquals("photo", pending.share)
        assertEquals("Backup/Camera", pending.remoteDir)
        assertEquals(20, pending.deleteCount)
        assertEquals(20, pending.groups)
        assertEquals(5, pending.samplePaths.size)
        assertTrue(pending.samplePaths.all { it.startsWith("Backup/Other/") })
        assertEquals(h.now, pending.createdAt)

        assertTrue(h.hasLog("去重安全闸：计划删除 20 项重复副本（20 组），达到安全阈值（≥20 项且覆盖半数以上重复组），已暂停执行，等待确认"))
        // 自动轮次、无实际去重：不写历史
        assertTrue(h.history.all.isEmpty())
    }

    @Test
    fun `安全闸拦截时手动执行仍写一条历史`() = runBlocking {
        val h = harness()
        h.smb.scanFn = { twentyGroups() }
        val out = h.run(checkTriggerConditions = false)
        assertEquals("无新文件，已是最新状态；去重待确认 20 项，请到首页确认", out.message)
        assertEquals(1, h.history.added.size)
        assertTrue(h.history.added[0].message.contains("去重待确认 20 项"))
    }

    @Test
    fun `安全闸已确认后继续删除`() = runBlocking {
        val h = harness()
        h.dedupPending.approve = true
        h.smb.scanFn = { twentyGroups() }
        val out = h.run()

        assertEquals(20, h.smb.moved.size)
        assertEquals(listOf("p1" to 20), h.dedupPending.approvalCalls)
        assertTrue(h.dedupPending.saved.isEmpty())
        assertTrue(h.hasLog("去重安全闸：用户已确认，继续处理 20 项重复副本"))
        assertEquals("无新文件，已是最新状态；去重清理 20 项重复副本", out.message)
        assertEquals(20, h.ledger.recorded.single().size)
        assertEquals(20, h.fileLogs.all.count { it.action == FileAction.DEDUP })
    }

    @Test
    fun `跳过本轮刚上传的副本`() = runBlocking {
        val h = EngineHarness(
            dedupProfile().copy(parallelUpload = false, maxPerRun = 300)
        )
        h.files = listOf(ef("dup.jpg", 100L))
        h.smb.uploadAction = { call ->
            com.dsh.photobak.smb.UploadResult(
                action = FileAction.UPLOADED,
                remotePath = "Backup/Other/dup.jpg",
                sha256 = "sha-dup",
            )
        }
        h.smb.scanFn = { dupScan() }
        val out = h.run()

        assertEquals(1, out.uploaded)
        assertEquals("上传 1 项", out.message)
        assertTrue(h.smb.moved.isEmpty())
        assertTrue(h.ledger.recorded.isEmpty())
        assertTrue(h.hasLog("– 去重跳过本轮刚上传的 Backup/Other/dup.jpg（保留另一份，下轮再处理）"))
        assertTrue(h.hasLog("去重完成：移入回收站 0 项重复副本"))
    }

    @Test
    fun `去重抛异常不影响本轮结果`() = runBlocking {
        val h = harness()
        h.smb.scanFn = { throw IOException("scan bad") }
        val out = h.run()
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals("无新文件，已是最新状态", out.message)
        assertTrue(h.hasLog("去重失败：IOException scan bad"))
        assertTrue(h.ledger.recorded.isEmpty())
    }

    @Test
    fun `台账写入失败在结果与日志中披露`() = runBlocking {
        val h = harness()
        h.smb.scanFn = { dupScan() }
        h.ledger.recordError = IOException("ledger bad")
        val out = h.run()

        assertTrue(out.message.contains("去重清理 1 项重复副本"))
        assertTrue(out.message.endsWith("；去重台账写入失败，下轮可能重复上传"))
        assertTrue(h.hasLog("去重台账写入失败（1 条）：IOException ledger bad"))
        // deduped>0 时自动轮写历史，历史里的 message 必须同样披露
        assertEquals(out.message, h.history.last?.message)
    }

    @Test
    fun `剩余待传时不在本轮做尾部去重`() = runBlocking {
        val h = EngineHarness(dedupProfile().copy(maxPerRun = 1))
        h.files = listOf(ef("1.jpg", 10L), ef("2.jpg", 10L))
        h.smb.scanFn = { dupScan() }
        val out = h.run()

        assertEquals(1, out.uploaded)
        assertEquals(1, out.remaining)
        assertEquals("上传 1 项，剩余 1 项待下次", out.message)
        assertTrue(h.smb.calls.none { it.startsWith("scan:") })
        assertTrue(h.hasLog("去重：本轮还有 1 项待传，留到最后一轮再比对"))
        assertEquals(0, h.history.last?.deduped)
    }

    @Test
    fun `回收站过期归档被清理`() = runBlocking {
        val h = harness()
        h.now = LocalDate.of(2026, 12, 31).atStartOfDay(ZoneId.systemDefault())
            .plusHours(12).toInstant().toEpochMilli()
        h.smb.dirExistsFn = { it == RecycleBin.ROOT }
        h.smb.listDirsFn = {
            listOf(SmbEntry("20261130", true), SmbEntry("20261210", true), SmbEntry("bad", true))
        }
        h.smb.scanFn = { RemoteScan(emptyList(), 0, 0, false) }
        h.run()

        assertEquals(listOf(".photobak-recycle/20261130"), h.smb.deletedTrees)
        assertEquals(listOf(RecycleBin.ROOT), h.smb.listDirsCalls)
        assertTrue(h.hasLog("回收站：已删除过期归档 .photobak-recycle/20261130"))
        assertTrue(h.hasLog("回收站：共清理 1 个超过 30 天的归档目录"))
    }

    @Test
    fun `回收站清理失败只记日志`() = runBlocking {
        val h = harness()
        h.now = LocalDate.of(2026, 12, 31).atStartOfDay(ZoneId.systemDefault())
            .plusHours(12).toInstant().toEpochMilli()
        h.smb.dirExistsFn = { it == RecycleBin.ROOT }
        h.smb.listDirsFn = { listOf(SmbEntry("20261130", true)) }
        h.smb.deleteTreeError = { IOException("locked") }
        h.smb.scanFn = { dupScan() }
        val out = h.run()

        assertTrue(h.hasLog("回收站清理失败 .photobak-recycle/20261130：IOException locked"))
        // 清理失败不阻断后面的去重删除
        assertEquals(1, h.smb.moved.size)
        assertEquals(BackupStatus.SUCCESS, out.status)
    }
}
