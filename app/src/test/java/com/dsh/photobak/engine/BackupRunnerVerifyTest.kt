package com.dsh.photobak.engine

import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.Layout
import com.dsh.photobak.util.DedupLedger
import com.dsh.photobak.util.DirListing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/** 远端对账（索引说已备份、远端是否还在）与去重台账 tombstone 阶段。 */
class BackupRunnerVerifyTest {

    private val a = ef("a.jpg", 100L)

    private fun H(): EngineHarness {
        val h = EngineHarness()
        h.files = listOf(a)
        h.index = FakeIndex(mapOf(a.indexKey to "sha-a.jpg"))
        return h
    }

    @Test
    fun `远端校验发现缺失时移除索引并重新上传`() = runBlocking {
        val h = H()
        h.smb.listFn = { DirListing.Missing }
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, out.uploaded)
        assertEquals(1, h.smb.uploads.size)
        assertEquals("sha-a.jpg", h.index.entries[a.indexKey])
        assertTrue(h.index.flushCount >= 2)
        assertTrue(h.hasLog("远端校验：本地记录 1 项，1 项在远端已不存在，重新上传（目标目录为空或不存在）"))
        assertTrue(h.tracker.phases.contains(com.dsh.photobak.core.state.RunState.Phase.CHECK))
    }

    @Test
    fun `分层布局子目录缺失时不标目标目录为空`() = runBlocking {
        val h = EngineHarness(
            profile = EngineHarness.defaultProfile().copy(layout = Layout.YEAR_MONTH)
        )
        val jan = LocalDate.of(2026, 1, 5).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val f = ef("a.jpg", 100L, jan)
        h.files = listOf(f)
        h.index = FakeIndex(mapOf(f.indexKey to "sha"))
        h.smb.listFn = { DirListing.Missing }
        val out = h.run()

        assertEquals(1, out.uploaded)
        assertTrue(h.hasLog("远端校验：本地记录 1 项，1 项在远端已不存在，重新上传"))
        assertFalse(h.hasLog("（目标目录为空或不存在）"))
    }

    @Test
    fun `远端校验全部在位时判无新文件`() = runBlocking {
        val h = H()
        val listedDirs = ArrayList<String>()
        h.smb.listFn = { dir ->
            listedDirs += dir
            DirListing.Found(setOf("a.jpg"))
        }
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals("无新文件，已是最新状态", out.message)
        assertTrue(h.smb.uploads.isEmpty())
        assertEquals(listOf("Backup/Camera"), listedDirs)
        assertTrue(h.hasLog("远端校验：1 项均在位"))
    }

    @Test
    fun `远端校验列出结果未知时不判缺失`() = runBlocking {
        val h = H()
        h.smb.listFn = { DirListing.Unknown }
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertTrue(h.smb.uploads.isEmpty())
        assertFalse(h.hasLog("远端校验："))
        assertFalse(h.hasLog("远端校验失败"))
    }

    @Test
    fun `远端校验列目录异常按未知处理不误判缺失`() = runBlocking {
        val h = H()
        h.smb.listFn = { throw IOException("list fail") }
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertTrue(h.smb.uploads.isEmpty())
        assertFalse(h.hasLog("在远端已不存在"))
        assertFalse(h.hasLog("均在位"))
    }

    @Test
    fun `远端校验连接失败时沿用本地记录`() = runBlocking {
        val h = H()
        h.smb.resolveShareError = IOException("no route")
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertTrue(h.smb.uploads.isEmpty())
        assertEquals("无新文件，已是最新状态", out.message)
        assertTrue(h.hasLog("远端校验失败，按本地记录判断增量：IOException no route"))
    }

    @Test
    fun `多目录校验只重传缺失目录里的文件`() = runBlocking {
        val h = EngineHarness(
            profile = EngineHarness.defaultProfile().copy(layout = Layout.YEAR_MONTH)
        )
        val jan = LocalDate.of(2026, 1, 5).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val feb = LocalDate.of(2026, 2, 5).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val janFile = ef("jan.jpg", 10L, jan)
        val febFile = ef("feb.jpg", 20L, feb)
        h.files = listOf(janFile, febFile)
        h.index = FakeIndex(mapOf(janFile.indexKey to "s1", febFile.indexKey to "s2"))
        h.smb.listFn = { dir ->
            if (dir.endsWith("/01")) DirListing.Found(setOf("jan.jpg")) else DirListing.Missing
        }
        val out = h.run()

        assertEquals(1, out.uploaded)
        assertEquals(listOf("feb.jpg"), h.smb.uploads.map { it.file.displayName })
        assertTrue(h.hasLog("远端校验：本地记录 2 项，1 项在远端已不存在，重新上传"))
        assertFalse(h.hasLog("（目标目录为空或不存在）"))
    }

    @Test
    fun `远端校验并行列目录受并发上限约束`() = runBlocking {
        val h = EngineHarness(
            profile = EngineHarness.defaultProfile().copy(layout = Layout.YEAR_MONTH)
        )
        h.listConcurrency = 2
        val files = (1..4).map { month ->
            val millis = LocalDate.of(2026, month, 5)
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ef("m$month.jpg", 10L, millis)
        }
        h.files = files
        h.index = FakeIndex(files.associate { it.indexKey to "s" })
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        h.smb.listFn = { dir ->
            val now = active.incrementAndGet()
            maxActive.accumulateAndGet(now) { x, y -> maxOf(x, y) }
            try {
                Thread.sleep(80)
                DirListing.Found(setOf("m${dir.substringAfterLast("/").toInt()}.jpg"))
            } finally {
                active.decrementAndGet()
            }
        }
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(2, maxActive.get())
        assertTrue(h.hasLog("远端校验：4 项均在位"))
        assertTrue(h.smb.uploads.isEmpty())
    }

    // ------------------------------------------------------------ 去重台账 tombstone

    private fun ledgerHarness(): EngineHarness {
        val h = EngineHarness()
        h.files = listOf(a)
        h.ledger.entries += DedupLedger.Entry(
            deletedPath = "Backup/Camera/a.jpg",
            keeperPath = "Backup/Other/a.jpg",
            size = 100L,
            at = 1_000L,
        )
        return h
    }

    @Test
    fun `台账保留副本仍在时跳过上传并写入索引`() = runBlocking {
        val h = ledgerHarness()
        h.smb.existsFn = { it == "Backup/Other/a.jpg" }
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals("无新文件，已是最新状态；1 项重复副本保留在其它目录", out.message)
        assertTrue(h.smb.uploads.isEmpty())
        assertTrue(h.index.entries.containsKey(a.indexKey))
        assertTrue(h.index.flushCount >= 1)
        assertTrue(h.hasLog("去重保留：1 项重复副本已保留在其它目录，本轮不重复上传"))
        assertTrue(h.ledger.removed.isEmpty())
    }

    @Test
    fun `台账保留副本已不在时清理台账并恢复上传`() = runBlocking {
        val h = ledgerHarness()
        h.smb.existsFn = { false }
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, out.uploaded)
        assertEquals(1, h.smb.uploads.size)
        assertEquals(listOf(listOf("Backup/Camera/a.jpg")), h.ledger.removed)
        assertFalse(h.hasLog("去重保留"))
    }

    @Test
    fun `台账核对探测失败时本轮判失败`() = runBlocking {
        val h = ledgerHarness()
        h.smb.existsFn = { throw IOException("probe fail") }
        val out = h.run()

        assertEquals(BackupStatus.FAILED, out.status)
        assertFalse(out.ok)
        assertTrue(out.message.startsWith("去重台账核对失败，无法确认重复副本状态："))
        assertTrue(h.smb.uploads.isEmpty())
        assertTrue(h.hasLog("去重台账核对失败：Backup/Camera/a.jpg（IOException probe fail），本轮按失败处理"))
    }

    @Test
    fun `台账清理失败只记日志不影响上传`() = runBlocking {
        val h = ledgerHarness()
        h.smb.existsFn = { false }
        h.ledger.removeError = IOException("ledger rm fail")
        val out = h.run()

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, out.uploaded)
        assertTrue(h.hasLog("去重台账清理失败：ledger rm fail"))
    }

    @Test
    fun `全量模式跳过台账核对直接重传`() = runBlocking {
        val h = ledgerHarness()
        h.smb.existsFn = { true }
        val out = h.run(forceAll = true)

        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(1, out.uploaded)
        assertEquals(1, h.smb.uploads.size)
        assertTrue(h.ledger.removed.isEmpty())
        assertFalse(h.hasLog("去重保留"))
    }

    @Test
    fun `台账大小不一致时不匹配`() = runBlocking {
        val h = ledgerHarness()
        h.files = listOf(ef("a.jpg", 999L))
        h.smb.existsFn = { true }
        val out = h.run()

        assertEquals(1, out.uploaded)
        assertEquals(1, h.smb.uploads.size)
        assertFalse(h.hasLog("去重保留"))
        assertTrue(h.ledger.removed.isEmpty())
    }

    @Test
    fun `台账条目为空时不触发探测与建连接`() = runBlocking {
        val h = EngineHarness()
        h.files = listOf(a)
        h.index = FakeIndex(mapOf(a.indexKey to "sha"))
        h.smb.listFn = { DirListing.Found(setOf("a.jpg")) }
        var existsCalls = 0
        h.smb.existsFn = { existsCalls++; false }
        val out = h.run()
        assertEquals(BackupStatus.SUCCESS, out.status)
        assertEquals(0, existsCalls)
        assertEquals(1, h.smbFactoryCalls)
    }
}
