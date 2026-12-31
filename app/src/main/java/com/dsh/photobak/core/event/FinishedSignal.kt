package com.dsh.photobak.core.event

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 备份完成信号：替代 v1 的 `util.BackupEvents` 全局 object。
 *
 * 每次备份收尾 [notifyFinished] 更新 [finishedAt]（注入时钟的毫秒值；0 表示从未完成）。
 * 首页订阅它刷新状态卡与任务卡片；实例由 [com.dsh.photobak.core.AppContainer] 持有，
 * 可多实例、单测互不干扰。
 */
class FinishedSignal(
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val _finishedAt = MutableStateFlow(0L)
    val finishedAt: StateFlow<Long> = _finishedAt.asStateFlow()

    fun notifyFinished() {
        _finishedAt.value = clock()
    }
}
