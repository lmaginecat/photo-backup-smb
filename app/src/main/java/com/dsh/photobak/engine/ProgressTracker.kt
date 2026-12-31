package com.dsh.photobak.engine

import com.dsh.photobak.util.Formats
import java.util.concurrent.atomic.AtomicLong

/**
 * 上传进度转发：串行单文件进度 + 小文件成波聚合进度 + 5 秒心跳日志。
 *
 * 与 v1 `BackupEngine.ByteProgress` / `RunStatus` 调用口径逐条对齐：
 * - 进度帧按 150ms 节流（128 KB 一次回调，不节流会把界面刷爆）；
 * - 日志按 5 秒心跳打一条（逐块打会把 500 行环形日志冲掉）；
 * - 波聚合按文件累加字节，帧由 [RunTracker.parallel] 自身再节流；
 * - 时钟由外部注入，单测不需要真实等待。
 */
class ProgressTracker(
    private val total: Int,
    private val tracker: RunTracker,
    private val clock: () -> Long,
    private val onProgress: ((EngineProgress) -> Unit)?,
    private val log: (String) -> Unit,
) {

    /** 串行上传开始：发首帧并返回字节回调。 */
    fun serialStart(position: Int, file: EngineFile): (Long) -> Unit {
        tracker.beginFile(position + 1, total, file.displayName, file.size)
        onProgress?.invoke(EngineProgress(position + 1, total, file.displayName, 0L, file.size))
        return SerialReporter(position + 1, file)
    }

    /**
     * 并行波开始：发聚合首帧（reset=true）并返回波进度对象。
     * 每波成员的上传回调通过 [Wave.reporterFor] 取。
     */
    fun waveStart(wave: List<Pair<Int, EngineFile>>): Wave {
        val names = wave.joinToString("、") { it.second.displayName.take(18) }
        val label = "并行 ${wave.size} 项：$names"
        val processedBefore = wave.first().first
        val waveTotal = wave.sumOf { it.second.size }.coerceAtLeast(1L)
        val perFile = wave.associate { it.second.indexKey to AtomicLong(0L) }
        tracker.parallel(processedBefore + 1, total, label, 0L, waveTotal, reset = true)
        onProgress?.invoke(EngineProgress(processedBefore + 1, total, label, 0L, waveTotal))
        return Wave(processedBefore + 1, label, waveTotal, perFile)
    }

    inner class Wave(
        private val index: Int,
        private val label: String,
        private val waveTotal: Long,
        private val perFile: Map<String, AtomicLong>,
    ) {
        fun reporterFor(file: EngineFile): (Long) -> Unit = { done ->
            perFile[file.indexKey]?.set(done)
            val sum = perFile.values.sumOf { it.get() }
            tracker.parallel(index, total, label, sum, waveTotal, reset = false)
            onProgress?.invoke(EngineProgress(index, total, label, sum, waveTotal))
        }
    }

    private inner class SerialReporter(
        private val index: Int,
        private val file: EngineFile,
    ) : (Long) -> Unit {

        private val startedAt = clock()
        private var lastLogAt = startedAt
        private var lastEmitAt = 0L

        override fun invoke(done: Long) {
            val now = clock()
            if (now - lastEmitAt >= EMIT_INTERVAL_MS) {
                lastEmitAt = now
                tracker.bytes(done)
                onProgress?.invoke(EngineProgress(index, total, file.displayName, done, file.size))
            }
            if (file.size <= 0L) return
            if (now - lastLogAt < HEARTBEAT_MS) return
            lastLogAt = now

            val percent = (done * 100 / file.size).toInt().coerceIn(0, 100)
            val elapsed = (now - startedAt).coerceAtLeast(1L)
            val speed = done * 1000L / elapsed
            log("… 上传中 ${file.displayName} $percent%（${Formats.size(speed)}/s）")
        }
    }

    private companion object {
        const val HEARTBEAT_MS = 5_000L
        const val EMIT_INTERVAL_MS = 150L
    }
}
