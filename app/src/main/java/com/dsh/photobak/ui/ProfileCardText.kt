package com.dsh.photobak.ui

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.util.Formats

/**
 * 任务卡片第二、三行的文案。
 *
 * 抽成纯函数是因为这里有个容易写错的规则：任务正在跑的时候，**不能**再显示
 * 「上次 刚刚：进行中」——上一轮的结果混着本轮状态，读起来自相矛盾，而且
 * 会把实时进度挤下去。运行中只留配置摘要，进度由进度条与 tvRun 承担。
 */
object ProfileCardText {

    /** 配置摘要：含视频 · 同名跳过 · 根目录 · 去重 · 仅 Wi-Fi */
    fun base(profile: BackupProfile): String = buildString {
        append(if (profile.includeVideos) "含视频" else "仅图片")
        append(" · 同名")
        append(profile.conflict.label)
        append(" · ")
        append(profile.layout.shortLabel)
        if (profile.dedup) append(" · 去重")
        if (profile.wifiOnly) append(" · 仅 Wi-Fi")
        if (profile.chargingOnly) append(" · 仅充电")
    }

    /**
     * @param running 这份配置此刻是否正在执行
     */
    fun meta(
        profile: BackupProfile,
        last: BackupRecord?,
        running: Boolean,
        now: Long = System.currentTimeMillis(),
    ): String {
        val base = base(profile)
        if (running) return base

        return buildString {
            append(base)
            append(" · ")
            append(
                if (last == null) {
                    "尚未执行"
                } else {
                    "上次 ${Formats.relative(last.startedAt, now)}：${last.status.label}"
                }
            )
            if (last != null && last.status != BackupStatus.SUCCESS && last.message.isNotBlank()) {
                append("\n")
                append(last.message)
            }
        }
    }
}
