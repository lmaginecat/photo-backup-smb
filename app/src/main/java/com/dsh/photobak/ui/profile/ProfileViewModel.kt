package com.dsh.photobak.ui.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.domain.model.Layout
import com.dsh.photobak.domain.model.SourceKind
import com.dsh.photobak.domain.schedule.ScheduleWindow

/**
 * 新建/编辑任务页的表单状态（v4-d 引入，替代 ProfileActivity 上一堆可变字段）。
 *
 * 状态字段跨旋转存活（ViewModel）；文案与校验全部是可 JVM 直测的纯逻辑：
 * - 源/远程目录/Wi-Fi/定时窗口的展示文案；
 * - 保存前三道校验（名称 / 相册 / 目录）；
 * - 保存成功后的日志拼接（去重三态 + 触发器摘要）。
 *
 * BackupProfile 的组装需要读 View 控件（开关/输入框），留在 Activity。
 */
class ProfileViewModel : ViewModel() {

    var sourceKind: SourceKind = SourceKind.FOLDER
    var sourceTreeUri: String = ""
    var sourceLabel: String = ""
    var albumId: Long = 0L
    var albumName: String = ""
    var remoteDir: String = ""
    var layout: Layout = Layout.FLAT
    var wifiSsid: String = ""
    var scheduleDays: String = ScheduleWindow.formatDays(ScheduleWindow.ALL_DAYS)
    var scheduleStartMinute: Int = ScheduleWindow.DEFAULT_START_MINUTE
    var scheduleWindowHours: Int = ScheduleWindow.DEFAULT_WINDOW_HOURS

    /** 编辑已有任务时的回填。 */
    fun loadFrom(existing: BackupProfile) {
        sourceKind = existing.sourceKind
        sourceTreeUri = existing.sourceTreeUri
        sourceLabel = existing.sourceLabel
        albumId = existing.albumId
        albumName = existing.albumName
        remoteDir = existing.remoteDir
        layout = existing.layout
        wifiSsid = existing.wifiSsid
        scheduleDays = existing.scheduleDays
        scheduleStartMinute = existing.scheduleStartMinute
        scheduleWindowHours = existing.scheduleWindowHours
    }

    // ---- 展示文案 ----

    fun sourceText(): String = when {
        sourceKind == SourceKind.ALBUM && albumName.isNotBlank() -> "相册 · $albumName"
        sourceKind == SourceKind.FOLDER && sourceLabel.isNotBlank() -> sourceLabel
        sourceKind == SourceKind.FOLDER && sourceTreeUri.isNotBlank() -> sourceTreeUri
        else -> "未选择"
    }

    fun sourceHint(): String = when (sourceKind) {
        SourceKind.ALBUM -> "来自系统相册，可在目标目录里做增量对比"
        SourceKind.FOLDER -> "来自系统目录选择器，可指定相册之外的任意目录"
    }

    fun wifiText(): String = if (wifiSsid.isBlank()) {
        "Wi-Fi 绑定：未绑定（不限制 Wi-Fi 名称）"
    } else {
        "Wi-Fi 绑定：$wifiSsid（仅在该 Wi-Fi 下自动备份）"
    }

    fun scheduleText(enabled: Boolean): String = if (enabled) {
        ScheduleWindow.describe(
            ScheduleWindow.parseDays(scheduleDays), scheduleStartMinute, scheduleWindowHours
        )
    } else {
        "未启用（点此设置）"
    }

    fun scheduleActionText(enabled: Boolean): String = if (enabled) "更改" else "设置"

    // ---- 保存校验 ----

    fun validateName(name: String): String? =
        if (name.isBlank()) "请填写任务名称" else null

    fun validateSource(): String? = when {
        sourceKind == SourceKind.ALBUM && albumId == 0L -> "请选择要备份的相册"
        sourceKind == SourceKind.FOLDER && sourceTreeUri.isBlank() -> "请选择手机源目录"
        else -> null
    }

    // ---- 保存成功后的日志 ----

    /**
     * 「任务已保存：…」日志正文。去重三态 + Wi-Fi/定时窗口/串行上传触发器摘要，
     * 拼接规则与 v1.7.1 逐字一致（C2）。
     */
    fun savedLogText(profile: BackupProfile): String {
        val dedupText = when {
            !profile.dedup -> "）"
            profile.dedupRecycle -> "，跨目录去重开（删除进回收站）" + "）"
            else -> "，跨目录去重开（直接删除）" + "）"
        }
        val triggerText = buildString {
            if (profile.wifiSsid.isNotBlank()) append("，仅限 Wi-Fi「${profile.wifiSsid}」")
            if (profile.scheduleEnabled) {
                append("，定时窗口：")
                append(
                    ScheduleWindow.describe(
                        ScheduleWindow.parseDays(profile.scheduleDays),
                        profile.scheduleStartMinute,
                        profile.scheduleWindowHours,
                    )
                )
            }
            if (!profile.parallelUpload) append("，小文件串行上传")
        }
        return "任务已保存：${profile.name}（${profile.displaySource} → ${profile.remoteDirText}" +
            "，${profile.layout.label}，同名${profile.conflict.label}" + dedupText + triggerText
    }

    companion object {

        /** 备份源/目标/结构变更后增量清单将重建的提示。 */
        fun scopeChangedHint(name: String): String =
            "「$name」的备份源/目标目录/保存类型已变更，增量清单将在下次执行时重建"

        fun factory(): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ProfileViewModel() as T
        }
    }
}
