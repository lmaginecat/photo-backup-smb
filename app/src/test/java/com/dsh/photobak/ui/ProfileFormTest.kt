package com.dsh.photobak.ui

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.domain.model.ConflictPolicy
import com.dsh.photobak.domain.model.Layout
import com.dsh.photobak.domain.model.SourceKind
import com.dsh.photobak.domain.schedule.ScheduleWindow
import com.dsh.photobak.ui.profile.ProfileViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新建/编辑任务页的表单状态、校验与保存文案（ProfileViewModel 纯逻辑，RK-01）。
 * 文案与拼接规则和 v1.7.1 逐字一致（C2）。
 */
class ProfileFormTest {

    private fun vm(): ProfileViewModel = ProfileViewModel()

    private fun profile(
        name: String = "旅行照",
        dedup: Boolean = false,
        dedupRecycle: Boolean = false,
        wifiSsid: String = "",
        scheduleEnabled: Boolean = false,
        scheduleDays: String = ScheduleWindow.formatDays(ScheduleWindow.ALL_DAYS),
        scheduleStartMinute: Int = ScheduleWindow.DEFAULT_START_MINUTE,
        scheduleWindowHours: Int = ScheduleWindow.DEFAULT_WINDOW_HOURS,
        parallelUpload: Boolean = true,
        remoteDir: String = "手机备份",
        sourceLabel: String = "DCIM",
    ) = BackupProfile(
        name = name,
        sourceKind = SourceKind.FOLDER,
        sourceLabel = sourceLabel,
        remoteDir = remoteDir,
        dedup = dedup,
        dedupRecycle = dedupRecycle,
        wifiSsid = wifiSsid,
        scheduleEnabled = scheduleEnabled,
        scheduleDays = scheduleDays,
        scheduleStartMinute = scheduleStartMinute,
        scheduleWindowHours = scheduleWindowHours,
        parallelUpload = parallelUpload,
    )

    // ---- 校验 ----

    @Test
    fun `任务名称不能为空`() {
        assertEquals("请填写任务名称", vm().validateName(""))
        assertEquals("请填写任务名称", vm().validateName("   "))
        assertNull(vm().validateName("旅行照"))
    }

    @Test
    fun `相册源必须选中相册`() {
        val v = vm()
        v.sourceKind = SourceKind.ALBUM
        v.albumId = 0L
        assertEquals("请选择要备份的相册", v.validateSource())
        v.albumId = -12345L
        assertNull(v.validateSource())
    }

    @Test
    fun `目录源必须选择目录`() {
        val v = vm()
        v.sourceKind = SourceKind.FOLDER
        v.sourceTreeUri = ""
        assertEquals("请选择手机源目录", v.validateSource())
        v.sourceTreeUri = "content://tree/primary:DCIM"
        assertNull(v.validateSource())
    }

    // ---- 展示文案 ----

    @Test
    fun `源展示按类型与内容分组`() {
        val v = vm()
        assertEquals("未选择", v.sourceText())

        v.sourceKind = SourceKind.FOLDER
        v.sourceLabel = "DCIM"
        assertEquals("DCIM", v.sourceText())

        v.sourceLabel = ""
        v.sourceTreeUri = "content://tree/primary:DCIM"
        assertEquals("content://tree/primary:DCIM", v.sourceText())

        v.sourceKind = SourceKind.ALBUM
        v.albumName = "相机"
        assertEquals("相册 · 相机", v.sourceText())
    }

    @Test
    fun `源提示按类型区分`() {
        val v = vm()
        v.sourceKind = SourceKind.ALBUM
        assertEquals("来自系统相册，可在目标目录里做增量对比", v.sourceHint())
        v.sourceKind = SourceKind.FOLDER
        assertEquals("来自系统目录选择器，可指定相册之外的任意目录", v.sourceHint())
    }

    @Test
    fun `Wi-Fi 绑定文案区分已绑与未绑`() {
        val v = vm()
        assertEquals("Wi-Fi 绑定：未绑定（不限制 Wi-Fi 名称）", v.wifiText())
        v.wifiSsid = "Home-5G"
        assertEquals("Wi-Fi 绑定：Home-5G（仅在该 Wi-Fi 下自动备份）", v.wifiText())
    }

    @Test
    fun `定时窗口未启用时给可操作提示`() {
        assertEquals("未启用（点此设置）", vm().scheduleText(enabled = false))
        assertEquals("设置", vm().scheduleActionText(enabled = false))
        assertEquals("更改", vm().scheduleActionText(enabled = true))
    }

    @Test
    fun `定时窗口启用时描述与窗口函数一致`() {
        val v = vm()
        v.scheduleDays = ScheduleWindow.formatDays(setOf(1, 3, 5))
        v.scheduleStartMinute = 2 * 60
        v.scheduleWindowHours = 3
        val expected = ScheduleWindow.describe(
            ScheduleWindow.parseDays(v.scheduleDays), v.scheduleStartMinute, v.scheduleWindowHours
        )
        assertEquals(expected, v.scheduleText(enabled = true))
    }

    // ---- 保存成功日志 ----

    @Test
    fun `未开去重时日志以右括号收尾`() {
        val text = vm().savedLogText(profile())
        assertEquals(
            "任务已保存：旅行照（DCIM → 手机备份，保存到根目录（默认），同名跳过）",
            text,
        )
    }

    @Test
    fun `去重进回收站与直接删除的三态文案`() {
        val recycle = vm().savedLogText(profile(dedup = true, dedupRecycle = true))
        assertEquals(
            "任务已保存：旅行照（DCIM → 手机备份，保存到根目录（默认），同名跳过，跨目录去重开（删除进回收站））",
            recycle,
        )
        val direct = vm().savedLogText(profile(dedup = true, dedupRecycle = false))
        assertEquals(
            "任务已保存：旅行照（DCIM → 手机备份，保存到根目录（默认），同名跳过，跨目录去重开（直接删除））",
            direct,
        )
    }

    @Test
    fun `触发器摘要拼接 Wi-Fi 定时窗口与串行上传`() {
        val text = vm().savedLogText(
            profile(
                wifiSsid = "Home-5G",
                scheduleEnabled = true,
                parallelUpload = false,
            )
        )
        val expectedWindow = ScheduleWindow.describe(
            ScheduleWindow.parseDays(ScheduleWindow.formatDays(ScheduleWindow.ALL_DAYS)),
            ScheduleWindow.DEFAULT_START_MINUTE,
            ScheduleWindow.DEFAULT_WINDOW_HOURS,
        )
        assertEquals(
            "任务已保存：旅行照（DCIM → 手机备份，保存到根目录（默认），同名跳过）" +
                "，仅限 Wi-Fi「Home-5G」" +
                "，定时窗口：$expectedWindow" +
                "，小文件串行上传",
            text,
        )
    }

    @Test
    fun `同名策略与布局标签进日志`() {
        val p = profile().copy(conflict = ConflictPolicy.RENAME, layout = Layout.YEAR_MONTH)
        val text = vm().savedLogText(p)
        assertTrue(text.contains("同名重命名"))
        assertTrue(text.contains("按年/月保存"))
    }

    // ---- 回填与提示 ----

    @Test
    fun `编辑已有任务时回填全部表单字段`() {
        val existing = BackupProfile(
            id = "p1",
            name = "旅行照",
            sourceKind = SourceKind.ALBUM,
            albumId = -42L,
            albumName = "相机",
            sourceLabel = "相册 · 相机",
            remoteDir = "手机备份/2026",
            layout = Layout.YEAR_MONTH,
            wifiSsid = "Home-5G",
            scheduleEnabled = true,
            scheduleDays = ScheduleWindow.formatDays(setOf(6, 7)),
            scheduleStartMinute = 120,
            scheduleWindowHours = 4,
        )
        val v = vm()
        v.loadFrom(existing)
        assertEquals(SourceKind.ALBUM, v.sourceKind)
        assertEquals(-42L, v.albumId)
        assertEquals("相机", v.albumName)
        assertEquals("相册 · 相机", v.sourceLabel)
        assertEquals("手机备份/2026", v.remoteDir)
        assertEquals(Layout.YEAR_MONTH, v.layout)
        assertEquals("Home-5G", v.wifiSsid)
        assertEquals(ScheduleWindow.formatDays(setOf(6, 7)), v.scheduleDays)
        assertEquals(120, v.scheduleStartMinute)
        assertEquals(4, v.scheduleWindowHours)
    }

    @Test
    fun `备份源变更提示文案`() {
        assertEquals(
            "「旅行照」的备份源/目标目录/保存类型已变更，增量清单将在下次执行时重建",
            ProfileViewModel.scopeChangedHint("旅行照"),
        )
    }
}
