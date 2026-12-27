package com.dsh.photobak.backup

import com.dsh.photobak.util.Formats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 一次正在进行的备份的实时状态。
 *
 * 存在的理由：历史记录只在任务**结束**后写入终态，界面过去也只在
 * [com.dsh.photobak.util.BackupEvents.finishedAt] 上刷新——于是一个 531 MB 的
 * 视频传了两分钟，卡片上还写着「空闲」，日志里也只有一行「开始备份」，
 * 用户完全没法判断到底在跑还是卡死了。
 *
 * 纯数据 + 纯计算，不依赖 Android，可以直接单测（百分比、文案、速率）。
 */
data class LiveRun(
    val profileId: String,
    val profileName: String,
    val phase: Phase,
    /** 当前是本轮第几项（1 起）。 */
    val index: Int = 0,
    /** 本轮待处理项数。 */
    val total: Int = 0,
    val fileName: String = "",
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    /** 当前这个文件开始传输的时刻，用来算速率。 */
    val fileStartedAt: Long = 0L,
    /** 用户手动暂停中：进度保持不变，等待「继续」；不允许再叠加推进。 */
    val paused: Boolean = false,
    /** 当前是小文件并行上传：index 表示已完成文件数+1，bytes 表示本波合计进度。 */
    val concurrent: Boolean = false,
) {
    enum class Phase { SCAN, CHECK, UPLOAD, DEDUP }

    val filePercent: Int
        get() = if (bytesTotal <= 0L) 0 else (bytesDone * 100 / bytesTotal).toInt().coerceIn(0, 100)

    /** 有确定的百分比可画，否则进度条走不确定态。 */
    val hasPercent: Boolean
        get() = phase == Phase.UPLOAD && total > 0

    /**
     * 总体进度 0~100：已完成项数 + 当前文件已传的字节比例。
     * 单个大文件占满一整格时，进度条也不会一直卡在 0 —— 这正是"看得出在动"的关键。
     */
    val percent: Int
        get() {
            if (total <= 0) return 0
            val finished = (index - 1).coerceAtLeast(0).toDouble()
            val part = if (bytesTotal > 0L) {
                (bytesDone.toDouble() / bytesTotal).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            return (((finished + part) * 100) / total).toInt().coerceIn(0, 100)
        }

    fun text(): String = when (phase) {
        Phase.SCAN -> "正在扫描备份源…"
        Phase.CHECK -> "正在核对远端已有文件…"
        Phase.DEDUP -> "正在比对跨目录重复文件…"
        Phase.UPLOAD -> buildString {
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

    /** 瞬时速率（字节/秒）。样本太短（<0.8 秒）时不给数字，避免出现离谱的值。 */
    fun bytesPerSecond(now: Long = System.currentTimeMillis()): Long {
        val elapsed = now - fileStartedAt
        if (elapsed < 800L || bytesDone <= 0L) return 0L
        return bytesDone * 1000L / elapsed
    }
}

/**
 * 全局唯一的"当前在跑什么"。
 *
 * BackupEngine 写，MainActivity 订阅（卡片进度条 + 顶部状态卡），
 * BackupService 也可以据此刷通知。写入按 150ms 节流——上传回调是按 128 KB
 * 触发的，一个 531 MB 视频会产生四千多次回调，不节流会把主线程刷爆。
 */
object RunStatus {

    private const val EMIT_INTERVAL_MS = 150L

    private val _live = MutableStateFlow<LiveRun?>(null)
    val live: StateFlow<LiveRun?> = _live.asStateFlow()

    /**
     * 已排队、等当前这轮结束就执行的任务。
     *
     * 执行中允许继续点别的任务，靠的是服务端的 TriggerQueue；如果界面不显示，
     * 用户点完只看到一句"已开始"、卡片却毫无变化，会以为请求丢了。
     */
    private val _queued = MutableStateFlow<Set<String>>(emptySet())
    val queued: StateFlow<Set<String>> = _queued.asStateFlow()

    private var lastEmitAt = 0L

    /** 本轮是否由用户主动「停止」中止（用于结果文案区分暂停中服务被停 vs 手动停止）。 */
    @Volatile
    private var manualStop = false

    /**
     * 批次级停止标记：在整个批次（多份任务）结束前一直有效。
     *
     * 只靠闸门的 aborted 不够——每份任务开始 [start] 时都会复位闸门，
     * 于是手动停止只中止当前这一份，后面的任务照跑。引擎/服务在每份任务
     * 开始前检查本标记，一旦为 true 就不再启动剩余任务。
     * 只在服务开启新一批任务时通过 [clearStopLatch] 清除。
     */
    @Volatile
    private var stopLatched = false

    /** 本批次是否已被手动停止（跨任务保持，直到新批次开始）。 */
    val isStopLatched: Boolean
        get() = stopLatched

    /** 暂停闸门：执行线程在检查点阻塞/恢复，界面通过 [LiveRun.paused] 观察状态。 */
    private val gate = PauseGate()

    /** 有任务在跑（含扫描阶段）。 */
    val running: Boolean
        get() = _live.value != null

    /** 当前是否有任务处于手动暂停中。 */
    val isPaused: Boolean
        get() = _live.value?.paused == true

    /**
     * 暂停当前任务。只在有任务执行时有效；返回 true 表示状态确实切到了暂停。
     * 暂停后上传循环会停在下一个检查点（≤128 KB），不再推进文件/字节。
     */
    fun pause(): Boolean {
        val current = _live.value ?: return false
        if (current.paused) return false
        val changed = gate.pause()
        // 已停止/中止的轮次里 gate.pause() 返回 false，不能把界面改成「已暂停」
        if (changed) _live.update { it?.copy(paused = true) }
        return changed
    }

    /** 继续被暂停的任务；返回 true 表示确实从暂停恢复。 */
    fun resume(): Boolean {
        val current = _live.value ?: return false
        if (!current.paused) return false
        val resumed = gate.resume()
        if (resumed) _live.update { it?.copy(paused = false) }
        return resumed
    }

    /**
     * 执行线程的暂停检查点：未暂停立即返回；暂停时阻塞到继续/中止。
     * 返回 false 表示本次执行已被中止（暂停期间后台服务被停止）。
     */
    fun awaitResume(): Boolean = gate.awaitResume()

    /**
     * 手动停止当前轮（通知栏 / 顶部按钮）：无论运行还是暂停都立即中止，
     * 已上传的保留，剩余文件留待下次。返回 true 表示状态确实切换到停止中。
     */
    fun stop(): Boolean {
        if (_live.value == null) return false
        if (!gate.stop()) return false
        manualStop = true
        stopLatched = true
        _live.update { it?.copy(paused = false) }
        lastEmitAt = 0L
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
     * 暂停期间服务被停止：唤醒阻塞线程并中止当前执行。
     * 返回 true 表示确有暂停中的执行被中止。未暂停时无效果。
     */
    fun abortPaused(): Boolean {
        val aborted = gate.abort()
        if (aborted) {
            // 让界面立刻退出“已暂停”态，随后引擎收尾时 finish() 会清空 live
            _live.update { it?.copy(paused = false) }
            lastEmitAt = 0L
        }
        return aborted
    }

    fun setQueued(ids: Collection<String>) {
        _queued.value = ids.toSet()
    }

    fun clearQueued() {
        _queued.value = emptySet()
    }

    fun start(profileId: String, profileName: String) {
        lastEmitAt = 0L
        manualStop = false
        // 新的一轮执行复位闸门：上一轮若被中止/暂停，不能把状态带到新任务上
        gate.reset()
        // 真正开跑了就不再是"排队中"
        _queued.value = _queued.value - profileId
        _live.value = LiveRun(
            profileId = profileId,
            profileName = profileName,
            phase = LiveRun.Phase.SCAN,
        )
    }

    fun phase(phase: LiveRun.Phase) {
        _live.update { it?.copy(phase = phase) }
    }

    /**
     * 执行期间任务被改名：实时状态跟着改名，否则顶部写旧名字、卡片写新名字，
     * 用户会以为编辑没同步。历史记录仍保留本次开始时的名称（它记的是那一次执行）。
     */
    fun rename(profileId: String, name: String) {
        _live.update { current ->
            if (current == null || current.profileId != profileId || current.profileName == name) {
                current
            } else {
                current.copy(profileName = name)
            }
        }
    }

    /** 开始处理第 [index] 项。每次换文件都强制发一帧，保证卡片立刻换名字。 */
    fun beginFile(index: Int, total: Int, name: String, size: Long) {
        lastEmitAt = 0L
        _live.update { current ->
            current?.copy(
                phase = LiveRun.Phase.UPLOAD,
                index = index,
                total = total,
                fileName = name,
                bytesDone = 0L,
                bytesTotal = size,
                fileStartedAt = System.currentTimeMillis(),
                concurrent = false,
            )
        }
    }

    /**
     * 小文件并行上传的聚合进度：同一波 3 个文件共用一个展示；
     * [index] 为本波第一个文件的位置（1 起），[bytesDone] 为本波合计已传字节。
     * [reset] 为 true 时强制发帧并重置速率计时（每波开始时调用一次）。
     */
    fun parallel(index: Int, total: Int, name: String, bytesDone: Long, bytesTotal: Long, reset: Boolean = false) {
        if (_live.value == null) return
        val now = System.currentTimeMillis()
        if (!reset && now - lastEmitAt < EMIT_INTERVAL_MS) return
        lastEmitAt = if (reset) 0L else now
        _live.update { current ->
            current?.copy(
                phase = LiveRun.Phase.UPLOAD,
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

    fun bytes(done: Long) {
        if (_live.value == null) return
        val now = System.currentTimeMillis()
        if (now - lastEmitAt < EMIT_INTERVAL_MS) return
        lastEmitAt = now
        _live.update { it?.copy(bytesDone = done) }
    }

    fun finish() {
        lastEmitAt = 0L
        manualStop = false
        _live.value = null
        gate.reset()
    }
}
