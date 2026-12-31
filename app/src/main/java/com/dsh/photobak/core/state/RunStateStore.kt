package com.dsh.photobak.core.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 运行时状态容器：可注入、可多实例、不做进程级全局共享。
 *
 * 迁移自 v1 的 `backup.RunStatus`（只保留「状态」这一半）：写入语义、150ms 节流、
 * 并行帧规则与原实现逐条等价；暂停/停止属于控制指令，由 [PauseController] 承担，
 * [markPaused] 由协调者调用以把控制结果反映到展示状态上。
 *
 * [clock] 与 [emitIntervalMs] 可注入，单测无需真实时间。
 */
class RunStateStore(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val emitIntervalMs: Long = DEFAULT_EMIT_INTERVAL_MS,
) {
    private val _live = MutableStateFlow<RunState?>(null)
    val live: StateFlow<RunState?> = _live.asStateFlow()

    /** 已排队、等当前这轮结束就执行的任务 id。 */
    private val _queued = MutableStateFlow<Set<String>>(emptySet())
    val queued: StateFlow<Set<String>> = _queued.asStateFlow()

    private var lastEmitAt = 0L

    val running: Boolean
        get() = _live.value != null

    val isPaused: Boolean
        get() = _live.value?.paused == true

    fun setQueued(ids: Collection<String>) {
        _queued.value = ids.toSet()
    }

    fun clearQueued() {
        _queued.value = emptySet()
    }

    /** 新一轮开始：复位节流，写入初始状态，并把该任务从排队集合移除。 */
    fun start(profileId: String, profileName: String) {
        lastEmitAt = 0L
        _queued.value = _queued.value - profileId
        _live.value = RunState(
            profileId = profileId,
            profileName = profileName,
            phase = RunState.Phase.SCAN,
        )
    }

    fun phase(phase: RunState.Phase) {
        _live.update { it?.copy(phase = phase) }
    }

    /** 执行期间任务被改名：实时状态跟着改名，历史记录仍保留本次开始时的名称。 */
    fun rename(profileId: String, name: String) {
        _live.update { current ->
            if (current == null || current.profileId != profileId || current.profileName == name) {
                current
            } else {
                current.copy(profileName = name)
            }
        }
    }

    /** 开始处理第 [index] 项。每次换文件都强制发一帧，保证界面立刻换名字。 */
    fun beginFile(index: Int, total: Int, name: String, size: Long) {
        lastEmitAt = 0L
        _live.update { current ->
            current?.copy(
                phase = RunState.Phase.UPLOAD,
                index = index,
                total = total,
                fileName = name,
                bytesDone = 0L,
                bytesTotal = size,
                fileStartedAt = clock(),
                concurrent = false,
            )
        }
    }

    /**
     * 小文件并行上传的聚合进度：同一波多个文件共用一个展示。
     * [reset] 为 true 时强制发帧并重置速率计时（每波开始时调用一次）。
     */
    fun parallel(
        index: Int,
        total: Int,
        name: String,
        bytesDone: Long,
        bytesTotal: Long,
        reset: Boolean = false,
    ) {
        if (_live.value == null) return
        val now = clock()
        if (!reset && now - lastEmitAt < emitIntervalMs) return
        lastEmitAt = if (reset) 0L else now
        _live.update { current ->
            current?.copy(
                phase = RunState.Phase.UPLOAD,
                index = index,
                total = total,
                fileName = name,
                bytesDone = bytesDone,
                bytesTotal = bytesTotal,
                fileStartedAt = if (reset || current.fileStartedAt == 0L) now else current.fileStartedAt,
                concurrent = true,
            )
        }
    }

    /** 串行上传的字节推进（节流）。 */
    fun bytes(done: Long) {
        if (_live.value == null) return
        val now = clock()
        if (now - lastEmitAt < emitIntervalMs) return
        lastEmitAt = now
        _live.update { it?.copy(bytesDone = done) }
    }

    /** 把暂停/恢复结果反映到展示状态；未在运行时无效果。 */
    fun markPaused(paused: Boolean) {
        _live.update { it?.copy(paused = paused) }
    }

    /** 本轮结束（含异常/中止路径）：清空实时状态并复位节流。 */
    fun finish() {
        lastEmitAt = 0L
        _live.value = null
    }

    /** 强制下一次写入不被节流（停止/中止后需要立刻刷新展示）。 */
    fun resetThrottle() {
        lastEmitAt = 0L
    }

    companion object {
        const val DEFAULT_EMIT_INTERVAL_MS = 150L
    }
}
