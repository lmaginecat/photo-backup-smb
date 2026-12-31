package com.dsh.photobak.core.state

import kotlinx.coroutines.flow.StateFlow

/**
 * v2 运行协调器：替代 v1 的 `backup.RunStatus` 全局 object。
 *
 * 组合 [states]（实时展示状态）与 [gate]（暂停/停止控制），补齐 v1 的批次级停止闩锁、
 * 排队集合与收尾文案；实例由 [com.dsh.photobak.core.AppContainer] 持有，可注入时钟、
 * 可多实例，单测互不污染。
 *
 * 状态迁移（与 v1 逐条等价）：
 * - `start`：复位暂停闸门与手动停止标记，把该任务从排队集合移除并写入初始状态；
 * - `pause` / `resume`：只在有任务运行时生效，同时把 paused 反映到展示状态；
 * - `stop`：无论运行还是暂停都中止本轮，置 manualStop + 批次级 [isStopLatched]；
 * - `abortPaused`：仅当暂停中才中止（服务被停止时），未暂停时不影响运行中的任务；
 * - `finish`：清空实时状态并复位闸门，但保留 [isStopLatched]（批次内跨任务有效）。
 */
class RunCoordinator(
    clock: () -> Long = { System.currentTimeMillis() },
    emitIntervalMs: Long = RunStateStore.DEFAULT_EMIT_INTERVAL_MS,
) {
    val states: RunStateStore = RunStateStore(clock, emitIntervalMs)
    val gate: PauseController = PauseController()

    val live: StateFlow<RunState?> get() = states.live
    val queued: StateFlow<Set<String>> get() = states.queued
    val running: Boolean get() = states.running
    val isPaused: Boolean get() = states.isPaused

    /** 本轮是否由用户主动「停止」中止（用于结果文案区分暂停中服务被停 vs 手动停止）。 */
    @Volatile
    private var manualStop = false

    /**
     * 批次级停止标记：在整个批次（多份任务）结束前一直有效。
     *
     * 只靠闸门的 aborted 不够——每份任务开始 [start] 时都会复位闸门，于是手动停止只中止
     * 当前这一份，后面的任务照跑。引擎/服务在每份任务开始前检查本标记，一旦为 true
     * 就不再启动剩余任务；只在服务开启新一批任务时通过 [clearStopLatch] 清除。
     */
    @Volatile
    private var stopLatched = false

    /** 本批次是否已被手动停止（跨任务保持，直到新批次开始）。 */
    val isStopLatched: Boolean
        get() = stopLatched

    /**
     * 暂停当前任务。只在有任务执行时有效；返回 true 表示状态确实切到了暂停。
     * 暂停后上传循环会停在下一个检查点（≤128 KB），不再推进文件/字节。
     */
    fun pause(): Boolean {
        val current = states.live.value ?: return false
        if (current.paused) return false
        if (!gate.pause()) return false
        states.markPaused(true)
        return true
    }

    /** 继续被暂停的任务；返回 true 表示确实从暂停恢复。 */
    fun resume(): Boolean {
        val current = states.live.value ?: return false
        if (!current.paused) return false
        if (!gate.resume()) return false
        states.markPaused(false)
        return true
    }

    /** 执行协程的暂停检查点：运行中立即返回 true；暂停时挂起，直到继续（true）或被中止（false）。 */
    suspend fun awaitResume(): Boolean = gate.awaitResume()

    /**
     * 手动停止当前轮（通知栏 / 顶部按钮）：无论运行还是暂停都立即中止，
     * 已上传的保留，剩余文件留待下次。返回 true 表示状态确实切换到停止中。
     */
    fun stop(): Boolean {
        if (states.live.value == null) return false
        if (!gate.stop()) return false
        manualStop = true
        stopLatched = true
        states.markPaused(false)
        states.resetThrottle()
        return true
    }

    /** 新一批次开始时清除上一批留下的停止标记（由服务在启动批次前调用）。 */
    fun clearStopLatch() {
        stopLatched = false
        manualStop = false
    }

    /** 本次中止的收尾文案：区分用户手动停止与暂停期间后台服务被关闭。 */
    fun stopMessage(): String =
        if (manualStop || stopLatched) "已手动停止" else "已停止（暂停期间后台服务已关闭）"

    /**
     * 暂停期间服务被停止：唤醒等待中的执行并中止当前轮。
     * 返回 true 表示确有暂停中的执行被中止。未暂停时无效果。
     */
    fun abortPaused(): Boolean {
        val aborted = gate.abort()
        if (aborted) {
            // 让界面立刻退出“已暂停”态，随后引擎收尾时 finish() 会清空 live
            states.markPaused(false)
            states.resetThrottle()
        }
        return aborted
    }

    fun setQueued(ids: Collection<String>) = states.setQueued(ids)

    fun clearQueued() = states.clearQueued()

    fun start(profileId: String, profileName: String) {
        manualStop = false
        // 新的一轮执行复位闸门：上一轮若被中止/暂停，不能把状态带到新任务上
        gate.reset()
        states.start(profileId, profileName)
    }

    fun phase(phase: RunState.Phase) = states.phase(phase)

    fun rename(profileId: String, name: String) = states.rename(profileId, name)

    fun beginFile(index: Int, total: Int, name: String, size: Long) =
        states.beginFile(index, total, name, size)

    fun parallel(index: Int, total: Int, name: String, bytesDone: Long, bytesTotal: Long, reset: Boolean = false) =
        states.parallel(index, total, name, bytesDone, bytesTotal, reset)

    fun bytes(done: Long) = states.bytes(done)

    fun finish() {
        manualStop = false
        states.finish()
        gate.reset()
    }
}
