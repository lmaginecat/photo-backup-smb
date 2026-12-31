package com.dsh.photobak.engine

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.util.SmbErrors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 上传调度：连续小文件成波并发（最多 [PARALLEL_WORKERS] 路），大文件串行。
 *
 * 调度规则与 v1.7.1 的线程池实现逐条对齐：
 * - 仅当任务开启 `parallelUpload` 且单文件满足 `1 <= size < 50MB` 才进波；
 * - 连续小文件按原顺序凑波，遇到大文件或凑满 3 个为止；波内只有 1 个则退回串行；
 * - 波内并发由结构化并发 + [Semaphore] 硬性封顶，取消沿协程树传播；
 * - 波结果按原顺序回给 [run] 的调用方（在跑批协程上串行落账，不跨线程改状态）；
 * - 单文件重试 0–5 次、间隔 `600ms × 第几次`（协程 `delay`，可取消）。
 *
 * 与 v1 的差异（均为等价或更安全）：重试等待用可取消的 `delay` 而非 `Thread.sleep`，
 * 并在取消时向上传播而不再吞掉 `CancellationException`；波内线程模型由线程池改为协程。
 */
internal class UploadPipeline(
    private val smb: EngineSmb,
    private val share: String,
    private val profile: BackupProfile,
    private val batch: List<EngineFile>,
    private val progress: ProgressTracker,
    /** 协程检查点：挂起等待恢复，被中止时抛 [RunAbortedException]。 */
    private val checkpoint: suspend () -> Unit,
    /** 传给阻塞式上传循环的检查点（每 128 KB 调用一次）。 */
    private val blockingCheckpoint: () -> Unit,
    private val retryDelay: suspend (Long) -> Unit,
    private val log: (String) -> Unit,
    private val beforeFile: (EngineFile) -> Unit,
    private val parallelWorkers: Int = PARALLEL_WORKERS,
    private val smallFileLimit: Long = SMALL_FILE_LIMIT,
) {

    /**
     * 按顺序处理 [batch]。返回 true 表示本轮因停止/中止而提前结束。
     * [applyResult] 在调用方协程上串行执行（串行项完成即刻应用，波内全部完成后按原顺序应用）。
     */
    suspend fun run(applyResult: (UploadTaskResult) -> Unit): Boolean {
        var aborted = false
        val semaphore = Semaphore(parallelWorkers)
        var position = 0
        while (position < batch.size && !aborted) {
            val file = batch[position]
            if (profile.parallelUpload && isSmallForParallel(file)) {
                val wave = ArrayList<Pair<Int, EngineFile>>()
                var next = position
                while (next < batch.size && wave.size < parallelWorkers && isSmallForParallel(batch[next])) {
                    wave += next to batch[next]
                    next++
                }
                aborted = if (wave.size == 1) {
                    processSerial(position, file, applyResult)
                } else {
                    processWave(wave, semaphore, applyResult)
                }
                position = next
            } else {
                aborted = processSerial(position, file, applyResult)
                position++
            }
        }
        return aborted
    }

    private suspend fun processSerial(
        position: Int,
        file: EngineFile,
        applyResult: (UploadTaskResult) -> Unit,
    ): Boolean {
        try {
            // 每个文件开始前也是检查点：上一文件刚传完时点暂停/停止，下一个不会抢先开始
            checkpoint()
        } catch (a: RunAbortedException) {
            return true
        }
        val reporter = progress.serialStart(position, file)
        beforeFile(file)
        val result = runUpload(file, reporter)
        if (result.error is RunAbortedException) return true
        applyResult(result)
        return false
    }

    private suspend fun processWave(
        wave: List<Pair<Int, EngineFile>>,
        semaphore: Semaphore,
        applyResult: (UploadTaskResult) -> Unit,
    ): Boolean {
        wave.forEach { beforeFile(it.second) }
        val waveProgress = progress.waveStart(wave)
        val results = coroutineScope {
            wave.map { (_, file) ->
                async { semaphore.withPermit { runUpload(file, waveProgress.reporterFor(file)) } }
            }.awaitAll()
        }
        var waveAborted = false
        for (result in results) {
            if (result.error is RunAbortedException) {
                waveAborted = true
                continue
            }
            applyResult(result)
        }
        return waveAborted
    }

    private suspend fun runUpload(file: EngineFile, reporter: ((Long) -> Unit)?): UploadTaskResult {
        return try {
            val outcome = withRetry(profile.retryCount) {
                smb.upload(
                    file = file,
                    share = share,
                    remoteBase = profile.remoteDir,
                    layout = profile.layout,
                    policy = profile.conflict,
                    onBytes = reporter,
                    checkpoint = blockingCheckpoint,
                )
            }
            UploadTaskResult(file, outcome, null)
        } catch (a: RunAbortedException) {
            UploadTaskResult(file, null, a)
        } catch (c: CancellationException) {
            UploadTaskResult(file, null, c)
        } catch (t: Throwable) {
            UploadTaskResult(file, null, t)
        }
    }

    /** 首次之外最多再试 [times] 次（0–5），间隔递增，避免连续冲击同一个坏连接。 */
    private suspend fun <T> withRetry(times: Int, block: () -> T): T {
        val attempts = times.coerceIn(0, 5) + 1
        var last: Throwable? = null
        for (attempt in 1..attempts) {
            try {
                return block()
            } catch (a: RunAbortedException) {
                throw a
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                last = t
                if (attempt < attempts) {
                    log("重试 $attempt/${attempts - 1}：${SmbErrors.describe(t).text}")
                    try {
                        retryDelay(600L * attempt)
                    } catch (c: CancellationException) {
                        throw c
                    }
                }
            }
        }
        throw last ?: IllegalStateException("上传失败")
    }

    private fun isSmallForParallel(file: EngineFile): Boolean =
        file.size in 1L until smallFileLimit

    companion object {
        const val SMALL_FILE_LIMIT = 50L * 1024 * 1024
        const val PARALLEL_WORKERS = 3
    }
}
