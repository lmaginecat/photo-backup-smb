package com.dsh.photobak.util

import com.dsh.photobak.core.state.RunState

/**
 * 运行中状态的展示文案：迁移自 v1 `LiveRun.text()`，逐字不变。
 *
 * 状态数据在 core（不依赖 Android、不内嵌文案），拼装放在 util 供 UI 与 Service 共用。
 */
fun RunState.text(): String = when (phase) {
    RunState.Phase.SCAN -> "正在扫描备份源…"
    RunState.Phase.CHECK -> "正在核对远端已有文件…"
    RunState.Phase.DEDUP -> "正在比对跨目录重复文件…"
    RunState.Phase.UPLOAD -> buildString {
        if (concurrent) append("并行 ")
        append(index)
        append('/')
        append(total)
        if (bytesTotal > 0L) {
            append(" · ")
            append(filePercent)
            append("%")
        }
        append(" · ")
        append(fileName)
        if (bytesTotal > 0L) {
            append("（")
            append(Formats.size(bytesDone))
            append(" / ")
            append(Formats.size(bytesTotal))
            append("）")
        }
    }
}
