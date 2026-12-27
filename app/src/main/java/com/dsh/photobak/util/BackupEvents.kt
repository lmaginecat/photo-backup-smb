package com.dsh.photobak.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 备份完成的进程内事件。
 * 首页靠它刷新状态卡与任务卡片，避免"刚备份完但界面还停在旧结果"。
 */
object BackupEvents {

    private val _finishedAt = MutableStateFlow(0L)
    val finishedAt: StateFlow<Long> = _finishedAt.asStateFlow()

    fun notifyFinished() {
        _finishedAt.value = System.currentTimeMillis()
    }
}
