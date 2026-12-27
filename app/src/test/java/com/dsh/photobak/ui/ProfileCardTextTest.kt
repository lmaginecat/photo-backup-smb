package com.dsh.photobak.ui

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.Layout
import com.dsh.photobak.data.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileCardTextTest {

    private val now = 1_800_000_000_000L

    private fun profile() = BackupProfile(
        id = "p1",
        name = "TestAlbum",
        sourceKind = SourceKind.ALBUM,
        sourceTreeUri = "",
        albumId = 1L,
        albumName = "TestAlbum",
        remoteDir = "PhotoBackup/TestAlbum",
        includeVideos = true,
        wifiOnly = true,
        chargingOnly = false,
        maxPerRun = 300,
        retryCount = 2,
        layout = Layout.FLAT,
        conflict = ConflictPolicy.SKIP,
    )

    private fun record(status: BackupStatus, startedAt: Long, message: String = "") = BackupRecord(
        id = "r1",
        profileId = "p1",
        profileName = "TestAlbum",
        sourceLabel = "相册 · TestAlbum",
        targetPath = "\\\\nas\\share",
        trigger = "打开 App",
        startedAt = startedAt,
        status = status,
        message = message,
    )

    @Test
    fun `运行中只显示配置摘要`() {
        val text = ProfileCardText.meta(
            profile = profile(),
            last = record(BackupStatus.RUNNING, now - 3_000),
            running = true,
            now = now,
        )
        assertEquals("含视频 · 同名跳过 · 根目录 · 仅 Wi-Fi", text)
        assertFalse(text.contains("上次"))
        assertFalse(text.contains("进行中"))
    }

    @Test
    fun `空闲时显示上次结果`() {
        val text = ProfileCardText.meta(
            profile = profile(),
            last = record(BackupStatus.SUCCESS, now - 5 * 60_000),
            running = false,
            now = now,
        )
        assertEquals("含视频 · 同名跳过 · 根目录 · 仅 Wi-Fi · 上次 5 分钟前：成功", text)
    }

    @Test
    fun `没有执行记录时说明尚未执行`() {
        val text = ProfileCardText.meta(profile(), last = null, running = false, now = now)
        assertTrue(text.endsWith(" · 尚未执行"))
    }

    @Test
    fun `失败时把原因带在下一行`() {
        val text = ProfileCardText.meta(
            profile = profile(),
            last = record(BackupStatus.FAILED, now - 60_000, message = "备份失败：连接超时"),
            running = false,
            now = now,
        )
        assertEquals(
            "含视频 · 同名跳过 · 根目录 · 仅 Wi-Fi · 上次 1 分钟前：失败\n备份失败：连接超时",
            text,
        )
    }

    @Test
    fun `开启跨目录去重时摘要里能看出来`() {
        val p = profile().copy(dedup = true)
        assertEquals("含视频 · 同名跳过 · 根目录 · 去重 · 仅 Wi-Fi", ProfileCardText.base(p))
    }

    @Test
    fun `仅图片 仅充电 时摘要相应变化`() {
        val p = profile().copy(includeVideos = false, wifiOnly = false, chargingOnly = true)
        assertEquals("仅图片 · 同名跳过 · 根目录 · 仅充电", ProfileCardText.base(p))
    }
}
