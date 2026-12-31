package com.dsh.photobak.core.event

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * v2 进程内事件总线：替代 v1 的 `BackupEvents` 全局 `object`。
 *
 * 每个容器持有一个或多个实例，订阅方拿到的就是被注入的那个对象，
 * 单测可独立创建互不干扰。容量满时 [emit] 返回 false（事件被丢弃），不阻塞调用方。
 */
class EventBus<T : Any>(capacity: Int = 16) {

    init {
        require(capacity > 0) { "capacity 必须大于 0" }
    }

    private val _events = MutableSharedFlow<T>(extraBufferCapacity = capacity)
    val events: SharedFlow<T> = _events.asSharedFlow()

    /** 尝试投递一条事件；无订阅者或缓冲已满时返回 false（不阻塞）。 */
    fun emit(event: T): Boolean = _events.tryEmit(event)
}
