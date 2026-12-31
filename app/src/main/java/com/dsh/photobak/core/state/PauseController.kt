package com.dsh.photobak.core.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * v2 手动暂停闸门：检查点改为**挂起等待**，不再阻塞线程。
 *
 * 行为与 v1 的 `backup.PauseGate` 逐条等价（状态机同样经 [reset]/[pause]/[resume]/
 * [abort]/[stop] 驱动，非法迁移返回 false），差异只在等待方式：
 * - v1：`lock.wait()` 占住 IO 线程，靠 `notifyAll()` / `interrupt()` 唤醒；
 * - v2：`awaitResume()` 挂起在 [state] 上，恢复/中止时立刻放行，不占线程。
 *
 * 状态迁移：
 * ```
 * RUNNING --pause--> PAUSED --resume--> RUNNING
 * PAUSED  --abort--> ABORTED
 * RUNNING --stop---> ABORTED
 * PAUSED  --stop---> ABORTED
 * ABORTED --reset--> RUNNING
 * ```
 */
class PauseController {

    enum class State { RUNNING, PAUSED, ABORTED }

    private val _state = MutableStateFlow(State.RUNNING)
    val state: StateFlow<State> = _state.asStateFlow()

    val isPaused: Boolean
        get() = _state.value == State.PAUSED

    /** 新一轮执行开始前复位：清掉上一轮可能残留的暂停/中止标记。 */
    @Synchronized
    fun reset() {
        _state.value = State.RUNNING
    }

    /** 暂停。返回 true 表示确实从运行切到了暂停；已暂停或已中止时返回 false。 */
    @Synchronized
    fun pause(): Boolean {
        if (_state.value != State.RUNNING) return false
        _state.value = State.PAUSED
        return true
    }

    /** 继续。返回 true 表示确实从暂停恢复到运行。 */
    @Synchronized
    fun resume(): Boolean {
        if (_state.value != State.PAUSED) return false
        _state.value = State.RUNNING
        return true
    }

    /**
     * 中止当前暂停（仅当确实处于暂停中）：唤醒等待者并让它沿调用链退出。
     * 未暂停时不产生任何影响，因此不会改变「服务停止时普通运行继续跑完」的既有行为。
     */
    @Synchronized
    fun abort(): Boolean {
        if (_state.value != State.PAUSED) return false
        _state.value = State.ABORTED
        return true
    }

    /**
     * 手动「停止」当前轮：无论是否处于暂停，都让检查点退出。
     * 与 [abort] 的区别是未暂停时也生效；返回 true 表示这次确实从「未中止」切到了「中止」。
     */
    @Synchronized
    fun stop(): Boolean {
        if (_state.value == State.ABORTED) return false
        _state.value = State.ABORTED
        return true
    }

    /**
     * 检查点：运行中立即返回 true；暂停时挂起，直到「继续」（true）或「被中止」（false）。
     * 协程取消沿 [kotlinx.coroutines.CancellationException] 正常传播。
     */
    suspend fun awaitResume(): Boolean {
        val current = _state.value
        if (current == State.RUNNING) return true
        if (current == State.ABORTED) return false
        val next = state.first { it != State.PAUSED }
        return next == State.RUNNING
    }
}
