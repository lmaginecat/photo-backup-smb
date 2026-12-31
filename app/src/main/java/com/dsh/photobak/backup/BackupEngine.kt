package com.dsh.photobak.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import com.dsh.photobak.data.BackupIndex
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.DedupPendingStore
import com.dsh.photobak.data.DedupStore
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.FileLog
import com.dsh.photobak.data.FileLogStore
import com.dsh.photobak.data.HistoryStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.data.SourceFile
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.domain.dedup.DedupSafety
import com.dsh.photobak.domain.dedup.RemoteDedup
import com.dsh.photobak.domain.path.RemotePath
import com.dsh.photobak.domain.plan.SpacePlanner
import com.dsh.photobak.domain.schedule.ScheduleWindow
import com.dsh.photobak.scan.AlbumScanner
import com.dsh.photobak.scan.SourceScanner
import com.dsh.photobak.smb.SmbClient
import com.dsh.photobak.smb.UploadResult
import com.dsh.photobak.util.BackupEvents
import com.dsh.photobak.util.DedupLedger
import com.dsh.photobak.util.DedupPending
import com.dsh.photobak.util.DirListing
import com.dsh.photobak.util.Formats
import com.dsh.photobak.util.HistoryPolicy
import com.dsh.photobak.util.IndexScope
import com.dsh.photobak.util.LogBus
import com.dsh.photobak.util.Parallel
import com.dsh.photobak.util.RecycleBin
import com.dsh.photobak.util.RemoteVerifier
import com.dsh.photobak.util.SmbErrors
import com.dsh.photobak.util.WifiSsid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 备份核心流程，Service 和 Worker 共用同一入口。
 *
 * 一次执行对应一份 [BackupProfile]：条件检查 → 扫描（相册或目录）→ 索引去重
 * → 逐条上传（含同名策略与重试）→ 落盘索引与逐文件明细 → 写一条历史记录。
 *
 * 单文件失败不中断整批：失败项不进索引，下一轮自动重试；[Outcome.skipped]
 * 单独计数，因为"远端已存在所以没传"和"传失败了"是完全不同的信号。
 */
object BackupEngine {

    /** 全局串行：SMB 连接不适合多任务并发，一次只跑一份配置。 */
    private val mutex = Mutex()

    /** 小文件并行上传阈值：单个 <50MB 的照片；大视频保持串行，避免抢占带宽。 */
    private const val SMALL_FILE_LIMIT = 50L * 1024 * 1024
    private const val PARALLEL_WORKERS = 3
    /** 残留 .part 超过这么久没有修改才清理，避免误删正在续传的临时文件。 */
    private const val STALE_PART_AGE_MS = 7L * 24 * 60 * 60 * 1000
    /** 上传过程中索引落盘的最小间隔：避免每文件/每波全量重写索引造成 O(n²) 写放大。 */
    private const val INDEX_FLUSH_INTERVAL_MS = 5_000L
    /** 远端校验并行列目录的线程数（目录间彼此独立，IO 密集）。 */
    private const val REMOTE_LIST_THREADS = 4

    /** 单个上传任务的结果（并行/串行共用）。 */
    private class UploadTaskResult(
        val file: SourceFile,
        val outcome: UploadResult?,
        val error: Throwable?,
    )

    data class Progress(
        val done: Int,
        val total: Int,
        val name: String,
        val bytesDone: Long = 0L,
        val bytesTotal: Long = 0L,
    ) {
        fun text(): String = buildString {
            append(done)
            append('/')
            append(total)
            if (bytesTotal > 0L) {
                append(" · ")
                append(bytesDone * 100 / bytesTotal)
                append("%")
            }
            append("：")
            append(name)
        }
    }

    data class Outcome(
        val ok: Boolean,
        val message: String,
        val uploaded: Int = 0,
        val failed: Int = 0,
        val skipped: Int = 0,
        val remaining: Int = 0,
        val status: BackupStatus = BackupStatus.SUCCESS,
        /** 本轮被手动停止/暂停中止；服务层不应自动续传下一批。 */
        val aborted: Boolean = false,
        /** 因远端空间不足留待下次的项数；非 0 时不自动续传（空间不会马上变多）。 */
        val deferred: Int = 0,
    )

    /**
     * 执行所有开启了「自动备份」的配置。
     *
     * [checkTriggerConditions] 为 false 时跳过每份任务的 Wi-Fi / 充电条件，
     * 供手动整轮请求使用；自动触发与定时任务保持默认 true。
     * [profileFilter] 可进一步限定本轮参与的任务（如定时窗口只跑启用定时窗口的任务）。
     */
    suspend fun runAuto(
        context: Context,
        trigger: String,
        checkTriggerConditions: Boolean = true,
        profileFilter: ((BackupProfile) -> Boolean)? = null,
        onProgress: ((Progress) -> Unit)? = null,
    ): List<Outcome> {
        val profiles = try {
            ProfileStore(context).autoEnabled().filter { profileFilter == null || profileFilter(it) }
        } catch (t: Throwable) {
            LogBus.log("读取任务配置失败（profile.json 可能已损坏）：${t.javaClass.simpleName} ${t.message}")
            return emptyList()
        }
        if (profiles.isEmpty()) {
            LogBus.log("没有开启自动备份的任务，跳过")
            return emptyList()
        }
        val connection = ConfigStore(context).loadConnection()
        val results = ArrayList<Outcome>()
        for (profile in profiles) {
            // 手动「停止」对整个批次生效：一份任务停止后，剩余任务不再启动
            if (RunStatus.isStopLatched) break
            val outcome = runProfile(
                context, profile, connection, trigger,
                checkTriggerConditions = checkTriggerConditions,
                onProgress = onProgress,
            )
            results += outcome
            if (outcome.aborted || RunStatus.isStopLatched) break
        }
        if (RunStatus.isStopLatched && results.size < profiles.size) {
            LogBus.log("手动停止：其余 ${profiles.size - results.size} 个任务未执行")
        }
        return results
    }

    /**
     * 执行单份配置。[forceAll] 为真时忽略增量索引，逐个文件按同名策略重新处理。
     * [checkTriggerConditions] 为 false 时忽略任务的 Wi-Fi / 充电条件（手动执行）。
     */
    suspend fun runProfile(
        context: Context,
        profile: BackupProfile,
        connection: SmbConnection,
        trigger: String,
        forceAll: Boolean = false,
        checkTriggerConditions: Boolean = true,
        onProgress: ((Progress) -> Unit)? = null,
    ): Outcome = withContext(Dispatchers.IO) {
        if (!mutex.tryLock()) {
            return@withContext Outcome(false, "已有备份任务在运行", status = BackupStatus.SKIPPED)
        }
        try {
            execute(context, profile, connection, trigger, forceAll, checkTriggerConditions, onProgress)
        } finally {
            // 兜底：取消/异常路径没有走 finish()，状态不清会让卡片永远停在"备份中"
            RunStatus.finish()
            mutex.unlock()
        }
    }

    /**
     * 手动暂停检查点：暂停时阻塞在这里，恢复后继续；暂停期间后台服务被停止则抛
     * [PauseAbortedException] 沿调用链退出（上传会先清理临时文件）。
     */
    private fun checkpoint() {
        if (!RunStatus.awaitResume()) throw PauseAbortedException()
    }

    private fun execute(
        context: Context,
        profile: BackupProfile,
        connection: SmbConnection,
        trigger: String,
        forceAll: Boolean,
        checkTriggerConditions: Boolean,
        onProgress: ((Progress) -> Unit)?,
    ): Outcome {
        var record = BackupRecord(
            id = UUID.randomUUID().toString(),
            profileId = profile.id,
            profileName = profile.name.ifBlank { "未命名任务" },
            sourceLabel = profile.displaySource,
            targetPath = profile.targetText(connection),
            trigger = trigger,
            startedAt = System.currentTimeMillis(),
            fullScan = forceAll,
        )
        // 记录先不落盘：自动轮次若扫完是「无新文件」，整轮不写历史（见 HistoryPolicy），
        // 避免高频检查轮次把 history.json 刷成数 MB、数万条。
        var recordPersisted = false
        val fileLogs = ArrayList<FileLog>()

        /** 去重台账写入失败时的说明；非空时追加进本轮结果，避免保护丢失被静默吞掉。 */
        var dedupLedgerWriteError: String? = null

        /** 被去重安全闸拦下、等待用户在首页确认的删除数量；非空时本轮结果里明确提示。 */
        var dedupPendingBlocked = 0

        fun writeHistory(target: BackupRecord, action: String) {
            val ok = saveHistory(context, action) { store ->
                if (recordPersisted) store.update(target) else store.add(target)
            }
            if (ok) recordPersisted = true
        }

        fun finish(
            status: BackupStatus,
            message: String,
            uploaded: Int = 0,
            failed: Int = 0,
            skipped: Int = 0,
            remaining: Int = 0,
            scanned: Int = 0,
            bytes: Long = 0L,
            deduped: Int = 0,
            deferred: Int = 0,
            aborted: Boolean = false,
            /** false 时不写历史记录，仅用于「自动检查且无新文件」的空轮次。 */
            recordHistory: Boolean = true,
        ): Outcome {
            // 先清掉实时状态：界面订阅到 null 就会把进度条收起、回到"上次备份"
            RunStatus.finish()
            val shownMessage = buildString {
                append(message)
                if (dedupPendingBlocked > 0 && !message.contains("去重待确认")) {
                    append("；去重待确认 $dedupPendingBlocked 项，请到首页确认")
                }
                if (dedupLedgerWriteError != null) {
                    append("；去重台账写入失败，下轮可能重复上传")
                }
            }
            val done = record.copy(
                status = status,
                message = shownMessage,
                uploaded = uploaded,
                failed = failed,
                skipped = skipped,
                deduped = deduped,
                remaining = remaining,
                scanned = scanned,
                bytes = bytes,
                finishedAt = System.currentTimeMillis(),
            )
            record = done
            if (recordHistory) {
                writeHistory(done, "更新")
                if (fileLogs.isNotEmpty()) {
                    appendFileLogs(context, fileLogs)
                }
            }
            LogBus.log(shownMessage)
            notifyEditedDuringRun(context, profile)
            BackupEvents.notifyFinished()
            return Outcome(
                ok = status == BackupStatus.SUCCESS || status == BackupStatus.PARTIAL,
                message = shownMessage,
                uploaded = uploaded,
                failed = failed,
                skipped = skipped,
                remaining = remaining,
                status = status,
                aborted = aborted,
                deferred = deferred,
            )
        }

        try {
            LogBus.log(
                "开始备份「${record.profileName}」（触发：$trigger${if (forceAll) "，全量" else ""}）"
            )
            // 从这里开始界面就能看到"在跑"：扫描阶段是「正在扫描备份源…」，
            // 上传阶段换成「3/7 · 42% · 文件名」。
            RunStatus.start(profile.id, record.profileName)

            if (!profile.isValid) {
                return finish(
                    BackupStatus.SKIPPED,
                    if (profile.sourceKind == SourceKind.ALBUM) {
                        "任务配置不完整：请先选择要备份的相册"
                    } else {
                        "任务配置不完整：请先选择源目录"
                    }
                )
            }
            if (!connection.isValid) {
                return finish(BackupStatus.FAILED, "连接信息不完整：服务器、共享名、用户名不能为空")
            }

            val blocked = checkConditions(context, profile)
            if (blocked != null) {
                if (checkTriggerConditions) {
                    return finish(BackupStatus.SKIPPED, blocked)
                }
                // 手动执行不看触发条件：留下明确日志，便于事后解释为什么非 Wi-Fi / 未充电也传了
                LogBus.log("手动执行：$blocked（本次忽略触发条件）")
            }

            RunStatus.phase(LiveRun.Phase.SCAN)
            LogBus.log("正在扫描${if (profile.sourceKind == SourceKind.ALBUM) "相册" else "源目录"}…")
            val files = scanSource(context, profile)
            if (files.isEmpty() && profile.sourceKind == SourceKind.ALBUM &&
                !AlbumScanner(context).albumExists(profile.albumId)
            ) {
                // 相册被删/被改名/存储重挂载后 bucketId 会失效，必须给出可操作的提示
                return finish(
                    BackupStatus.FAILED,
                    "相册「${profile.albumName}」不存在或无法访问，请重新选择相册"
                )
            }
            if (files.isEmpty()) {
                val what = if (profile.includeVideos) "图片/视频" else "图片"
                val where = if (profile.sourceKind == SourceKind.ALBUM) "相册" else "源目录"
                return finish(BackupStatus.SKIPPED, "${where}内没有可备份的${what}")
            }

            // 扫描期间用户可能已点了暂停：在进入远端校验/上传前停住
            checkpoint()

            val index = BackupIndex(context, profile.id, IndexScope.of(profile))
            val indexed = if (forceAll) emptyList() else files.filter { index.contains(it.indexKey) }
            val fresh = if (forceAll) files else files.filterNot { index.contains(it.indexKey) }

            var client: SmbClient? = null
            var share = connection.share

            /** 首次真正需要联远端时才建连接：无新文件且校验失败时不该报"连接失败"。 */
            fun openClient(): SmbClient {
                client?.let { return it }
                val created = SmbClient(connection)
                val resolved = created.resolveShare()
                if (resolved != connection.share) {
                    ConfigStore(context).saveConnection(connection.copy(share = resolved))
                    record = record.copy(targetPath = profile.targetText(connection.copy(share = resolved)))
                    // 还没落过记录时先只改内存里的 record：本轮若是自动空轮次，最终不会写历史
                    if (recordPersisted) writeHistory(record, "更新")
                }
                share = resolved
                client = created
                return created
            }

            /** 本轮刚写上去的远端路径（相对共享根，已归一化）。去重时不能删它们，
             *  否则「刚传上去 → 被判成较旧删掉 → 下轮再传」会来回搬数据。 */
            val justUploaded = HashSet<String>()

            val dedupLedger = DedupStore(context)

            /** 去重的执行壳：只负责开关与异常兜底，判定规则在 [RemoteDedup]。 */
            fun dedupOnce(): Int {
                // 暂停中不要开始新一轮远端扫描；被中止时直接向外抛，交给本轮收尾
                checkpoint()
                if (!profile.dedup) return 0
                // 本轮实际删掉的副本先在内存累积，循环结束后一次性落盘：
                // 每删一项就「读全文件→改→原子写+fsync」会在大批量清理时退化成 O(n²)。
                val deleted = ArrayList<DedupLedger.Delete>()
                return try {
                    val smb = openClient()
                    dedupRemote(
                        context, smb, share, profile, justUploaded,
                        onBlocked = { count -> dedupPendingBlocked = count },
                    ) { item, recycledTo ->
                        fileLogs += FileLog(
                            batchId = record.id,
                            profileId = profile.id,
                            name = item.name,
                            remotePath = if (recycledTo != null) recycledTo else item.path,
                            size = item.size,
                            action = FileAction.DEDUP,
                            message = if (recycledTo != null) {
                                "重复文件，已移入回收站；保留 ${item.keeperPath}"
                            } else {
                                "重复文件，已删除；保留 ${item.keeperPath}"
                            },
                        )
                        // 记台账：被删副本所属任务下一轮不能再把它当"缺失"补传回来，
                        // 否则会和本任务的去重互相删除，形成反复上传的循环。
                        deleted += DedupLedger.Delete(
                            deletedPath = item.path,
                            keeperPath = item.keeperPath,
                            size = item.size,
                            at = System.currentTimeMillis(),
                        )
                    }
                } catch (a: PauseAbortedException) {
                    throw a
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    // 去重是附加能力：删不掉就下一轮再来，不能让整次备份记成失败
                    LogBus.log("去重失败：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
                    0
                } finally {
                    // 即使中途异常/取消，已经删掉的文件也要记进台账，否则下轮会被当成缺失重传
                    if (deleted.isNotEmpty()) {
                        try {
                            dedupLedger.recordDeletes(deleted)
                        } catch (t: Throwable) {
                            val reason = "${t.javaClass.simpleName} ${t.message ?: ""}".trim()
                            dedupLedgerWriteError = reason
                            LogBus.log("去重台账写入失败（${deleted.size} 条）：$reason")
                        }
                    }
                }
            }

            // 去重台账：远端某副本被去重删掉后，对应任务下一轮会把它当"缺失/新文件"重传，
            // 去重又删掉另一份，如此往复（A 传→删 B→B 补传→删 A…）。这里在本轮校验/上传前
            // 先找出「目标落点已被去重删除、且保留副本仍在」的文件：写入索引并跳过本轮上传，
            // 从根上断开循环。保留副本被删掉（用户手动清理/换盘）时条目失效，恢复补传。
            var dedupSkipped = 0
            val tombstoned = HashSet<String>()
            if (!forceAll) {
                val ledgerEntries = dedupLedger.list()
                if (ledgerEntries.isNotEmpty()) {
                    // 台账建一次哈希索引：旧写法对每个源文件线性扫整份台账（O(文件数 × 台账条数)）
                    val matcher = DedupLedger.Matcher.of(ledgerEntries)
                    val candidates = ArrayList<Pair<String, DedupLedger.Entry>>()
                    for (file in files) {
                        val dest = RemotePath.destination(
                            profile.remoteDir, profile.layout, file.lastModified, file.remoteName()
                        )
                        val entry = matcher.match(dest, file.size) ?: continue
                        candidates += file.indexKey to entry
                    }
                    if (candidates.isNotEmpty()) {
                        // 探测失败（连不上服务器/查询异常）标记为未确认，绝不按「保留副本还在」
                        // 处理：否则该任务会把全部文件跳过并报「无新文件」成功，把一次根本没
                        // 执行的备份伪装成成功。
                        val verdicts = DedupLedger.inspect(candidates) { entry ->
                            openClient().exists(share, entry.keeperPath)
                        }
                        val dead = ArrayList<String>()
                        var unverified: DedupLedger.Verdict.Unverified? = null
                        for (verdict in verdicts) {
                            when (verdict) {
                                is DedupLedger.Verdict.KeepSkipped -> tombstoned += verdict.key
                                is DedupLedger.Verdict.Revoke -> dead += verdict.deletedPath
                                is DedupLedger.Verdict.Unverified -> if (unverified == null) unverified = verdict
                            }
                        }
                        if (dead.isNotEmpty()) {
                            runCatching { dedupLedger.remove(dead) }
                                .onFailure { LogBus.log("去重台账清理失败：${it.message}") }
                        }
                        val failed = unverified
                        if (failed != null) {
                            LogBus.log("去重台账核对失败：${failed.deletedPath}（${failed.reason}），本轮按失败处理")
                            return finish(
                                BackupStatus.FAILED,
                                "去重台账核对失败，无法确认重复副本状态：${failed.reason}"
                            )
                        }
                    }
                }
            }
            if (tombstoned.isNotEmpty()) {
                // 写进索引，保证下轮仍由台账判定，而不是被当成新文件
                tombstoned.forEach { index.add(it) }
                flushIndex(index)
                dedupSkipped = tombstoned.size
                LogBus.log("去重保留：$dedupSkipped 项重复副本已保留在其它目录，本轮不重复上传")
            }

            // 索引只记「我传过」，远端却是用户能直接删的目录。清空/重建共享后索引
            // 会说谎，旧逻辑就一直回「无新文件，已是最新状态」（用户看到的现象：
            // 目标目录明明空的，怎么都不备份）。这里按目录对一次账，缺的重新传。
            // 台账判定为"重复副本保留在其它目录"的文件不算缺失，不参与本次核对。
            val verifyTargets = indexed.filterNot { it.indexKey in tombstoned }
            var remoteMissing = emptyList<SourceFile>()
            if (verifyTargets.isNotEmpty()) {
                val entries = verifyTargets.map {
                    RemoteVerifier.Entry(it.indexKey, it.remoteName(), it.lastModified)
                }
                RunStatus.phase(LiveRun.Phase.CHECK)
                val verified = runCatching {
                    val smb = openClient()
                    // 并行预取各目录（最多 4 路）：分层布局下常有几十个目录，
                    // 串行列目录的耗时就是「目录数 × 往返时延」
                    RemoteVerifier.verifyAll(entries, profile.remoteDir, profile.layout) { dirs ->
                        val list = dirs.toList()
                        val results = Parallel.map(list, REMOTE_LIST_THREADS) { dir ->
                            runCatching { smb.listFileNames(share, dir) }.getOrDefault(DirListing.Unknown)
                        }
                        list.indices.associate { list[it] to results[it] }
                    }
                }.onFailure {
                    // 连不上/权限异常时沿用旧判断：宁可这轮少传，也不要误判成
                    // "远端全没了"而在 RENAME 策略下把照片再复制一份。
                    LogBus.log("远端校验失败，按本地记录判断增量：${it.javaClass.simpleName} ${it.message ?: ""}".trim())
                }.getOrNull()

                if (verified != null) {
                    if (verified.missingKeys.isNotEmpty()) {
                        val lost = verified.missingKeys.toSet()
                        remoteMissing = verifyTargets.filter { it.indexKey in lost }
                        remoteMissing.forEach { index.remove(it.indexKey) }
                        flushIndex(index)
                        LogBus.log(
                            "远端校验：本地记录 ${verifyTargets.size} 项，${remoteMissing.size} 项在远端已不存在，重新上传" +
                                if (verified.remoteMissing) "（目标目录为空或不存在）" else ""
                        )
                    } else if (verified.unverifiedDirs == 0) {
                        LogBus.log("远端校验：${verifyTargets.size} 项均在位")
                    }
                }
            }

            // 停止/暂停检查点：远端校验可能扫很多目录，用户此时点停止要尽快退出
            checkpoint()

            val pending = if (forceAll) files else fresh.filterNot { it.indexKey in tombstoned } + remoteMissing
            LogBus.log(
                "扫描 ${files.size} 项，待备份 ${pending.size} 项" +
                    if (forceAll) "（全量模式，忽略增量索引）" else ""
            )

            if (pending.isEmpty()) {
                // 没有新文件不代表没有事要做：上一轮可能因为限流/中断留下了重复副本
                val deduped = dedupOnce()
                val message = buildString {
                    append("无新文件，已是最新状态")
                    if (dedupSkipped > 0) append("；$dedupSkipped 项重复副本保留在其它目录")
                    if (deduped > 0) append("；去重清理 $deduped 项重复副本")
                }
                return finish(
                    BackupStatus.SUCCESS,
                    message,
                    scanned = files.size,
                    deduped = deduped,
                    // 自动检查且什么都没做：不写历史，避免空轮次把历史刷大；
                    // 手动执行永远记一条，用户点了要有结果可看。
                    recordHistory = HistoryPolicy.recordNoNewFiles(checkTriggerConditions, deduped),
                )
            }

            // 真的要开始处理文件了：先把「进行中」记录落盘，进程被杀时界面能识别为已中断
            if (!recordPersisted) writeHistory(record, "写入")

            val smb = openClient()

            // 全量模式一次处理完：它不吃增量索引，如果也按单次上限切片，每轮都会
            // 从 pending 头部取同样几个文件，永远推不动（实测 remaining 卡住不减）。
            // 非全量走切片，靠索引推进，配合服务层的续传逐批完成。
            val planned = if (forceAll) pending else pending.take(profile.maxPerRun.coerceAtLeast(1))
            val batchId = record.id
            var spaceDeferred = 0
            var spaceFree: Long? = null
            val batch: List<SourceFile> = run {
                // 上传前空间预检：放不下的文件标「空间不足，待下次」，不传一半失败。
                // 查询失败/服务器不返回（<=0）时直接跳过预检，绝不把「查不到」当「没空间」。
                val free = runCatching { smb.availableBytes(share) }.getOrNull()
                if (free == null || free <= 0L) return@run planned
                spaceFree = free
                val plan = SpacePlanner.plan(planned.map { it.size }, free)
                if (plan.deferred.isEmpty()) {
                    LogBus.log(
                        "空间预检：远端剩余 ${Formats.size(free)}，本批需要 ${Formats.size(plan.requiredBytes)}，空间充足"
                    )
                    planned
                } else {
                    spaceDeferred = plan.deferred.size
                    LogBus.log(
                        "空间预检：远端剩余 ${Formats.size(free)}，${spaceDeferred} 项因空间不足留待下次"
                    )
                    for (deferredIndex in plan.deferred) {
                        val file = planned[deferredIndex]
                        fileLogs += fileLog(
                            batchId = batchId,
                            profileId = profile.id,
                            file = file,
                            remotePath = file.remoteName(),
                            action = FileAction.DEFERRED,
                            message = "空间不足，待下次（远端剩余 ${Formats.size(free)}）",
                        )
                    }
                    plan.accepted.map { planned[it] }
                }
            }
            var uploaded = 0
            var failed = 0
            var skipped = 0
            var bytes = 0L

            if (batch.size > 1) {
                LogBus.log(
                    "本轮处理 ${batch.size} 项，共 ${Formats.size(batch.sumOf { it.size })}" +
                        if (profile.parallelUpload && batch.any { isSmallForParallel(it) }) {
                            "（小文件最多 $PARALLEL_WORKERS 路并行）"
                        } else ""
                )
            }

            var aborted = false
            var resumedCount = 0
            var resumedBytes = 0L
            val cleanedPartDirs = HashSet<String>()
            var lastIndexFlushAt = 0L

            /**
             * 索引落盘节流。
             *
             * 每次 flush 都要把整份索引（数万条键 + 哈希）重新编码、写文件并 fsync：
             * 旧逻辑是「每波（3 个文件）+ 每 5 个文件」各刷一次，1000 个小文件就是
             * 300+ 次全量重写，索引越大越慢——典型的 O(n²) 写放大。
             * 改成最多每 [INDEX_FLUSH_INTERVAL_MS] 一次；本轮结束（正常/异常/停止）
             * 都有兜底的 flushIndex，进程被杀最坏只丢最近几秒的索引进度（重传代价，
             * 不会漏备）。
             */
            fun flushIndexThrottled() {
                val now = System.currentTimeMillis()
                if (lastIndexFlushAt != 0L && now - lastIndexFlushAt < INDEX_FLUSH_INTERVAL_MS) return
                lastIndexFlushAt = now
                flushIndex(index)
            }

            fun relativeDirOf(file: SourceFile): String =
                RemotePath.join(profile.remoteDir, RemotePath.subDir(profile.layout, file.lastModified))

            /** 每个目标目录每轮只清一次过期 .part，避免每个文件都多一次列目录往返。 */
            fun cleanupParts(dir: String) {
                if (!cleanedPartDirs.add(dir.lowercase(Locale.US))) return
                runCatching { smb.cleanupStaleParts(share, dir, STALE_PART_AGE_MS) }
                    .onSuccess {
                        if (it > 0) {
                            LogBus.log("已清理 $it 个超过 7 天的残留 .part 临时文件（${dir.ifBlank { "共享根目录" }}）")
                        }
                    }
            }

            fun applyResult(result: UploadTaskResult) {
                val file = result.file
                val error = result.error
                if (error != null) {
                    if (error is CancellationException) throw error
                    failed++
                    val friendly = SmbErrors.describe(error)
                    LogBus.log("✗ ${file.displayName}：${friendly.text}（${friendly.detail}）".trim())
                    fileLogs += fileLog(batchId, profile.id, file, file.remoteName(), FileAction.FAILED, friendly.text)
                    return
                }
                val outcome = result.outcome ?: return
                when (outcome.action) {
                    FileAction.UPLOADED -> {
                        uploaded++
                        bytes += file.size
                        if (outcome.resumedFrom > 0L) {
                            resumedCount++
                            resumedBytes += outcome.resumedFrom
                        }
                        // 边传边算的 SHA-256 随索引入库，供「校验备份」完整校验使用
                        index.add(file.indexKey, outcome.sha256)
                        // result.remotePath 已经是相对共享根的完整路径（含任务目标目录），
                        // 不能再拼 profile.remoteDir，否则变成 A/A/x.jpg 永远对不上。
                        justUploaded += DedupLedger.normalize(outcome.remotePath)
                        flushIndexThrottled()
                        LogBus.log(
                            "✓ ${outcome.remotePath}（${file.sizeText()}）" +
                                if (outcome.resumedFrom > 0L) "，断点续传 ${Formats.size(outcome.resumedFrom)}" else ""
                        )
                        fileLogs += fileLog(batchId, profile.id, file, outcome.remotePath, FileAction.UPLOADED)
                    }

                    FileAction.SKIPPED -> {
                        skipped++
                        // 跳过也写索引：远端已有该文件，重复探测没有意义
                        index.add(file.indexKey)
                        LogBus.log("– ${file.displayName}：${outcome.message}")
                        fileLogs += fileLog(
                            batchId, profile.id, file, outcome.remotePath, FileAction.SKIPPED, outcome.message
                        )
                    }

                    FileAction.FAILED -> {
                        failed++
                        fileLogs += fileLog(
                            batchId, profile.id, file, outcome.remotePath, FileAction.FAILED, outcome.message
                        )
                    }

                    // 去重是本类自己的动作，upload() 不会返回它；DEFERRED 在空间预检阶段已记明细
                    FileAction.DEDUP, FileAction.DEFERRED -> Unit
                }
            }

            fun runUpload(file: SourceFile, reporter: ((Long) -> Unit)?): UploadTaskResult {
                return try {
                    val outcome = withRetry(profile.retryCount) {
                        smb.upload(
                            file = file,
                            share = share,
                            remoteBase = profile.remoteDir,
                            layout = profile.layout,
                            policy = profile.conflict,
                            resolver = context.contentResolver,
                            onBytes = reporter,
                            checkpoint = { checkpoint() },
                        )
                    }
                    UploadTaskResult(file, outcome, null)
                } catch (a: PauseAbortedException) {
                    UploadTaskResult(file, null, a)
                } catch (c: CancellationException) {
                    UploadTaskResult(file, null, c)
                } catch (t: Throwable) {
                    UploadTaskResult(file, null, t)
                }
            }

            fun processSerial(position: Int, file: SourceFile) {
                try {
                    // 每个文件开始前也是暂停检查点：上一文件刚传完时点暂停，
                    // 下一个文件不会抢先开始
                    checkpoint()
                } catch (a: PauseAbortedException) {
                    aborted = true
                    return
                }
                RunStatus.beginFile(position + 1, batch.size, file.displayName, file.size)
                onProgress?.invoke(Progress(position + 1, batch.size, file.displayName, 0L, file.size))
                cleanupParts(relativeDirOf(file))

                // 大文件上传时日志不能只有"开始"一行：每 5 秒吐一条带上百分比与
                // 瞬时速率的心跳，用户才知道是在动而不是卡死。
                val reporter = ByteProgress(file) { done ->
                    RunStatus.bytes(done)
                    onProgress?.invoke(Progress(position + 1, batch.size, file.displayName, done, file.size))
                }
                val result = runUpload(file, reporter)
                if (result.error is PauseAbortedException) {
                    aborted = true
                    return
                }
                applyResult(result)
            }

            /** 小文件成波并行（最多 3 个）：聚合进度，结果统一回主线程落索引/日志/明细。 */
            fun processWave(wave: List<Pair<Int, SourceFile>>, pool: ExecutorService) {
                val names = wave.joinToString("、") { it.second.displayName.take(18) }
                val label = "并行 ${wave.size} 项：$names"
                val processedBefore = wave.first().first
                val waveTotal = wave.sumOf { it.second.size }.coerceAtLeast(1L)
                val perFile = wave.associate { it.second.indexKey to AtomicLong(0L) }
                wave.forEach { (_, f) -> cleanupParts(relativeDirOf(f)) }
                fun reporterFor(file: SourceFile): (Long) -> Unit = { done ->
                    perFile[file.indexKey]?.set(done)
                    val sum = perFile.values.sumOf { it.get() }
                    RunStatus.parallel(processedBefore + 1, batch.size, label, sum, waveTotal, reset = false)
                    onProgress?.invoke(Progress(processedBefore + 1, batch.size, label, sum, waveTotal))
                }

                RunStatus.parallel(processedBefore + 1, batch.size, label, 0L, waveTotal, reset = true)
                onProgress?.invoke(Progress(processedBefore + 1, batch.size, label, 0L, waveTotal))

                val futures = wave.map { (_, f) -> pool.submit(Callable { runUpload(f, reporterFor(f)) }) }
                var waveAborted = false
                val results = futures.mapIndexed { index, future ->
                    try {
                        future.get()
                    } catch (e: ExecutionException) {
                        UploadTaskResult(wave[index].second, null, e.cause ?: e)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        UploadTaskResult(wave[index].second, null, PauseAbortedException())
                    }
                }
                for (result in results) {
                    if (result.error is PauseAbortedException) {
                        waveAborted = true
                        continue
                    }
                    applyResult(result)
                }
                if (waveAborted) aborted = true
            }

            val pool: ExecutorService? = if (profile.parallelUpload) {
                Executors.newFixedThreadPool(PARALLEL_WORKERS) { r ->
                    Thread(r, "photobak-upload").apply { isDaemon = true }
                }
            } else {
                null
            }
            try {
                var position = 0
                while (position < batch.size && !aborted) {
                    val file = batch[position]
                    if (pool != null && isSmallForParallel(file)) {
                        // 连续的小文件凑成一波（保持原有顺序），遇到大文件/数量到上限就停
                        val wave = ArrayList<Pair<Int, SourceFile>>()
                        var next = position
                        while (next < batch.size && wave.size < PARALLEL_WORKERS && isSmallForParallel(batch[next])) {
                            wave += next to batch[next]
                            next++
                        }
                        if (wave.size == 1) {
                            processSerial(position, file)
                        } else {
                            processWave(wave, pool)
                        }
                        position = next
                    } else {
                        processSerial(position, file)
                        position++
                    }
                }
            } finally {
                pool?.shutdownNow()
            }
            if (resumedCount > 0) {
                LogBus.log("断点续传：$resumedCount 个文件共续传 ${Formats.size(resumedBytes)}")
            }

            flushIndex(index)

            // 传完再比对：这样"刚补传的那份"按最新时间参与保留判定，不会先删后传。
            // 只在最后一轮做：单次上限把一批切成 4 轮时，没必要每轮都扫一遍整棵树
            // （1000 项的目录每次约 0.4 秒，轮数越多越浪费）。
            val remaining = pending.size - uploaded - skipped - failed
            val deduped = if (aborted) {
                LogBus.log("备份已停止：已上传 $uploaded 项，剩余 $remaining 项留待下次")
                0
            } else {
                try {
                    if (remaining == 0) {
                        dedupOnce()
                    } else {
                        if (profile.dedup) {
                            LogBus.log("去重：本轮还有 $remaining 项待传，留到最后一轮再比对")
                        }
                        0
                    }
                } catch (a: PauseAbortedException) {
                    aborted = true
                    0
                }
            }
            val status = when {
                aborted -> BackupStatus.SKIPPED
                // 空间不足导致一项都没处理：不算失败，明确归到「已跳过」
                failed == 0 && uploaded == 0 && skipped == 0 && spaceDeferred > 0 -> BackupStatus.SKIPPED
                failed == 0 -> BackupStatus.SUCCESS
                uploaded == 0 && skipped == 0 -> BackupStatus.FAILED
                else -> BackupStatus.PARTIAL
            }
            val message = if (aborted) {
                buildString {
                    append(RunStatus.stopMessage())
                    if (uploaded > 0) append("：已上传 $uploaded 项") else append("：未上传新文件")
                    if (skipped > 0) append("，跳过 $skipped 项")
                    if (failed > 0) append("，失败 $failed 项")
                    if (remaining > 0) append("，剩余 $remaining 项待下次")
                    if (dedupSkipped > 0) append("，重复副本保留 $dedupSkipped 项")
                    if (deduped > 0) append("，去重 $deduped 项")
                }
            } else {
                buildString {
                    if (uploaded > 0) {
                        append("上传 $uploaded 项")
                    } else if (spaceDeferred > 0 && skipped == 0 && failed == 0) {
                        append("空间不足，未上传")
                    } else {
                        append("没有新上传")
                    }
                    if (skipped > 0) append("，跳过 $skipped 项")
                    if (failed > 0) append("，失败 $failed 项")
                    if (spaceDeferred > 0) append("，空间不足 $spaceDeferred 项留待下次")
                    else spaceFree?.let { append("，远端剩余 ${Formats.size(it)}") }
                    if (remaining > 0) append("，剩余 $remaining 项待下次")
                    if (dedupSkipped > 0) append("，重复副本保留 $dedupSkipped 项")
                    if (deduped > 0) append("，去重 $deduped 项")
                }
            }

            return finish(
                status = status,
                message = message,
                uploaded = uploaded,
                failed = failed,
                skipped = skipped,
                remaining = remaining,
                scanned = files.size,
                bytes = bytes,
                deduped = deduped,
                deferred = spaceDeferred,
                aborted = aborted,
            )
        } catch (a: PauseAbortedException) {
            // 暂停期间后台服务被停止 / 用户手动停止：本轮按已停止收尾（已上传的索引已落盘，下次续传）
            return finish(
                BackupStatus.SKIPPED,
                RunStatus.stopMessage(),
                aborted = true,
            )
        } catch (c: CancellationException) {
            record = record.copy(
                status = BackupStatus.SKIPPED,
                message = "任务已取消",
                finishedAt = System.currentTimeMillis(),
            )
            writeHistory(record, "更新")
            throw c
        } catch (s: SecurityException) {
            // MediaStore 查询缺 READ_MEDIA_* 权限时抛这个，给出可操作的处置方式
            return finish(
                BackupStatus.FAILED,
                "缺少读取相册权限，请在系统设置里授权后重试，或改用「选择目录」"
            )
        } catch (t: Throwable) {
            // 捕获 Throwable 而非 Exception：jcifs-ng 在部分机型上初始化会抛
            // NoClassDefFoundError / ExceptionInInitializerError，这类 Error
            // 若漏出去会直接终止进程（用户看到的就是"闪退"）。
            val friendly = SmbErrors.describe(t)
            LogBus.log("备份失败详情：${friendly.detail}")
            return finish(
                BackupStatus.FAILED,
                "备份失败：${friendly.text}"
            )
        }
    }

    /**
     * 跨目录去重的执行部分：扫描「目标目录的上一级」→ 算计划 → 逐条删除。
     *
     * 范围定在目标目录的上一级，是为了照顾"同一个相册被两份任务覆盖"这种情况
     * （Camera 与 Screenshot 目录各自存了同一张截图），只扫任务自己的目录会漏掉。
     * 代价是目标目录在共享根下时会退化成整盘扫描，所以 [SmbClient.scanFiles] 带了
     * 深度与数量上限，并在触顶时明确写日志。
     *
     * 安全与可恢复：
     * - 计划删除数达到 [DedupSafety] 阈值时先暂停等首页确认，不直接删；
     * - 开启回收站（默认）时同共享内移动到 `.photobak-recycle/<日期>/<原路径>`，
     *   超过 30 天的归档目录在每轮去重前顺带清理；关闭回收站才永久删除。
     *
     * @param justUploaded 本轮刚上传的相对路径（经 [DedupLedger.normalize] 归一化），命中则跳过不删
     * @param onDeleted 回调参数：被处理的副本、移入回收站后的目标路径（永久删除时为 null）
     * @return 实际删除/归档的副本数
     */
    private fun dedupRemote(
        context: Context,
        smb: SmbClient,
        share: String,
        profile: BackupProfile,
        justUploaded: Set<String>,
        onBlocked: (Int) -> Unit = {},
        onDeleted: (RemoteDedup.Delete, String?) -> Unit,
    ): Int {
        val target = profile.remoteDir.trim().trim('/')
        val root = RemoteDedup.parentOf(target)
        val recycle = profile.dedupRecycle

        RunStatus.phase(LiveRun.Phase.DEDUP)
        if (recycle) cleanupRecycle(smb, share)
        LogBus.log("去重：比对 ${if (root.isEmpty()) "共享根目录" else root}（目标目录的上一级）")

        val scan = smb.scanFiles(share, root)
        // 去重扫描可能遍历上千文件；用户点了停止/暂停时不要在扫描里继续跑完
        checkpoint()
        if (scan.files.isEmpty()) {
            LogBus.log(
                "去重：目录内没有可比对的文件" +
                    if (scan.failedDirs > 0) "（${scan.failedDirs} 个目录读取失败）" else ""
            )
            return 0
        }

        val plan = RemoteDedup.plan(
            files = scan.files.map {
                RemoteDedup.Entry(
                    path = it.path,
                    size = it.size,
                    createdAt = it.createdAt,
                    modifiedAt = it.modifiedAt,
                )
            },
            preferDir = target,
        )
        LogBus.log(
            "去重：扫描 ${scan.dirs} 个目录、${scan.files.size} 个文件，命中 ${plan.groups} 组重复" +
                if (scan.truncated) "（已达扫描上限，本轮只处理已扫描部分）" else ""
        )
        if (plan.count == 0) {
            LogBus.log("去重：没有需要清理的重复副本")
            return 0
        }

        // 安全闸：批量清理先挂起等确认；用户确认过（且本轮数量未超过确认时）才继续
        DedupSafety.evaluate(plan)?.let { verdict ->
            val store = DedupPendingStore(context)
            val approved = store.consumeApproval(profile.id, plan.count)
            if (!approved) {
                store.save(
                    DedupPending(
                        profileId = profile.id,
                        profileName = profile.name,
                        share = share,
                        remoteDir = target,
                        deleteCount = plan.count,
                        groups = plan.groups,
                        samplePaths = plan.deletes.take(5).map { it.path },
                        createdAt = System.currentTimeMillis(),
                    )
                )
                onBlocked(plan.count)
                LogBus.log("去重安全闸：${verdict.message}")
                return 0
            }
            LogBus.log("去重安全闸：用户已确认，继续处理 ${plan.count} 项重复副本")
        }

        val day = RecycleBin.dayStamp(System.currentTimeMillis())
        var removed = 0
        for (item in plan.deletes) {
            // 去重删除也可能很多（上限 500）；暂停时同样要在两份之间停住
            checkpoint()
            if (DedupLedger.normalize(item.path) in justUploaded) {
                LogBus.log("– 去重跳过本轮刚上传的 ${item.path}（保留另一份，下轮再处理）")
                continue
            }
            var recycledTo: String? = null
            val result: Result<Unit> = if (recycle) {
                try {
                    // 目标重名时换一个带序号的名字，绝不覆盖回收站里已有的旧副本
                    val dest = RecycleBin.targetPath(item.path, day) { candidate ->
                        // 探测异常直接向上抛（宁可本轮不移动，也不在不知道是否重名时覆盖旧归档）
                        smb.exists(share, candidate)
                    }
                    smb.moveFile(share, item.path, dest)
                    recycledTo = dest
                    Result.success(Unit)
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            } else {
                runCatching { smb.deleteFile(share, item.path) }
            }
            val error = result.exceptionOrNull()
            if (error == null) {
                removed++
                if (recycledTo != null) {
                    LogBus.log("– 去重移入回收站 ${item.path} → $recycledTo（保留 ${item.keeperPath}）")
                } else {
                    LogBus.log("– 去重删除 ${item.path}（保留 ${item.keeperPath}）")
                }
                onDeleted(item, recycledTo)
            } else {
                LogBus.log(
                    "✗ 去重${if (recycle) "移入回收站" else "删除"}失败 ${item.path}：" +
                        SmbErrors.describe(error).text
                )
            }
        }

        LogBus.log(
            "去重完成：${if (recycle) "移入回收站" else "删除"} $removed 项重复副本" +
                if (plan.truncated) "（已达单轮上限 ${RemoteDedup.DEFAULT_LIMIT} 项，剩余下次继续）" else ""
        )
        return removed
    }

    /**
     * 清理回收站里超过保留期的日期目录。失败只记日志（例如老共享没有回收站目录），
     * 绝不能影响本轮备份与去重。
     */
    private fun cleanupRecycle(smb: SmbClient, share: String) {
        val exists = runCatching { smb.dirExists(share, RecycleBin.ROOT) }.getOrDefault(false)
        if (!exists) return
        val today = RecycleBin.dayStamp(System.currentTimeMillis())
        val dirs = runCatching { smb.listDirs(share, RecycleBin.ROOT) }.getOrNull() ?: return
        var removed = 0
        for (entry in dirs) {
            if (!RecycleBin.isExpired(entry.name, today)) continue
            val path = "${RecycleBin.ROOT}/${entry.name}"
            if (!RecycleBin.isOwnedPath(path)) continue
            runCatching { smb.deleteTree(share, path) }
                .onSuccess {
                    removed++
                    LogBus.log("回收站：已删除过期归档 $path")
                }
                .onFailure {
                    LogBus.log("回收站清理失败 $path：${it.javaClass.simpleName} ${it.message ?: ""}".trim())
                }
        }
        if (removed > 0) LogBus.log("回收站：共清理 $removed 个超过 ${RecycleBin.KEEP_DAYS} 天的归档目录")
    }

    /**
     * 本轮跑完后，看看任务在执行期间有没有被编辑/删除。
     *
     * 允许在执行期间自由编辑的前提，是"这一轮按开始时的快照跑完"这件事对用户透明：
     * 不提示的话，改完目标目录看到本次仍写到了老目录，会被当成保存失败。
     * 只写日志，不改变已经产生的结果。
     */
    private fun notifyEditedDuringRun(context: Context, snapshot: BackupProfile) {
        val latest = runCatching { ProfileStore(context).find(snapshot.id) }.getOrNull()
        when {
            latest == null -> LogBus.log(
                "任务「${snapshot.name}」已在本次执行期间被删除；本次执行未被中断，结果仍保留在历史记录中"
            )
            IndexScope.executionChanged(snapshot, latest) -> LogBus.log(
                "任务「${latest.name}」的配置在本次执行期间被修改；本次按开始时的配置完成，修改在下次执行生效"
            )
        }
    }

    private fun scanSource(context: Context, profile: BackupProfile): List<SourceFile> =
        when (profile.sourceKind) {
            SourceKind.ALBUM -> AlbumScanner(context).scan(profile.albumId, profile.includeVideos)
            SourceKind.FOLDER -> SourceScanner(context).scan(
                Uri.parse(profile.sourceTreeUri), profile.includeVideos
            )
        }

    private fun fileLog(
        batchId: String,
        profileId: String,
        file: SourceFile,
        remotePath: String,
        action: FileAction,
        message: String = "",
    ): FileLog = FileLog(
        batchId = batchId,
        profileId = profileId,
        name = file.displayName,
        remotePath = remotePath,
        size = file.size,
        action = action,
        message = message,
    )

    /**
     * 上传进度的转发器：字节回调给界面（[RunStatus]）与通知，日志按 5 秒心跳。
     *
     * 不逐块打日志——531 MB 的视频有四千多个 128 KB 回调，逐条打会把
     * 500 行的日志环形缓冲瞬间冲掉，反而看不到"开始/完成"这些关键行。
     */
    private class ByteProgress(
        private val file: SourceFile,
        private val onBytes: (Long) -> Unit,
    ) : (Long) -> Unit {

        private val startedAt = System.currentTimeMillis()
        private var lastLogAt = startedAt
        private var lastEmitAt = 0L

        override fun invoke(done: Long) {
            // 128 KB 一次回调，531 MB 就是四千多次。界面/通知都按 150ms 节流，
            // 否则光是刷新 ui 就能把上传拖慢。
            val now = System.currentTimeMillis()
            if (now - lastEmitAt >= EMIT_INTERVAL_MS) {
                lastEmitAt = now
                onBytes(done)
            }
            if (file.size <= 0L) return
            if (now - lastLogAt < HEARTBEAT_MS) return
            lastLogAt = now

            val percent = (done * 100 / file.size).toInt().coerceIn(0, 100)
            val elapsed = (now - startedAt).coerceAtLeast(1L)
            val speed = done * 1000L / elapsed
            LogBus.log("… 上传中 ${file.displayName} $percent%（${Formats.size(speed)}/s）")
        }

        private companion object {
            const val HEARTBEAT_MS = 5_000L
            const val EMIT_INTERVAL_MS = 150L
        }
    }

    /** 单文件重试：首次之外最多再试 [times] 次，间隔递增，避免连续冲击同一个坏连接。 */
    /**
     * 写盘失败不再静默吞掉，也不能因为"历史/明细写不进去"就中断正在进行的文件上传：
     * 记录失败原因到日志，上传结果照常返回。下次运行会重试写盘。
     */
    private fun saveHistory(context: Context, action: String, block: (HistoryStore) -> Unit): Boolean {
        return try {
            block(HistoryStore(context))
            true
        } catch (t: Throwable) {
            LogBus.log("历史记录${action}失败：${t.javaClass.simpleName} ${t.message}")
            false
        }
    }

    private fun appendFileLogs(context: Context, logs: List<FileLog>) {
        try {
            FileLogStore(context).appendAll(logs)
        } catch (t: Throwable) {
            LogBus.log("逐文件明细写入失败：${t.javaClass.simpleName} ${t.message}")
        }
    }

    private fun flushIndex(index: BackupIndex) {
        try {
            index.flush()
        } catch (t: Throwable) {
            LogBus.log("增量索引写入失败：${t.javaClass.simpleName} ${t.message}")
        }
    }

    private fun <T> withRetry(times: Int, block: () -> T): T {
        val attempts = times.coerceIn(0, 5) + 1
        var last: Throwable? = null

        for (attempt in 1..attempts) {
            try {
                return block()
            } catch (a: PauseAbortedException) {
                throw a
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                last = t
                if (attempt < attempts) {
                    LogBus.log("重试 $attempt/${attempts - 1}：${SmbErrors.describe(t).text}")
                    runCatching { Thread.sleep(600L * attempt) }
                }
            }
        }
        throw last ?: IllegalStateException("上传失败")
    }

    private fun isSmallForParallel(file: SourceFile): Boolean =
        file.size in 1L until SMALL_FILE_LIMIT

    private fun checkConditions(context: Context, profile: BackupProfile): String? {
        if (profile.scheduleEnabled) {
            val days = ScheduleWindow.parseDays(profile.scheduleDays)
            if (!ScheduleWindow.inWindow(
                    LocalDateTime.now(), days, profile.scheduleStartMinute, profile.scheduleWindowHours
                )
            ) {
                return "已跳过：不在定时窗口内（${ScheduleWindow.describe(days, profile.scheduleStartMinute, profile.scheduleWindowHours)}）"
            }
        }
        if (profile.wifiSsid.isNotBlank()) {
            val current = WifiSsid.current(context)
            if (current == null) {
                return "已跳过：无法读取当前 Wi-Fi 名称（需授予定位权限并开启定位），任务绑定「${profile.wifiSsid}」"
            }
            if (!current.equals(profile.wifiSsid, ignoreCase = false)) {
                return "已跳过：当前 Wi-Fi「$current」不是任务绑定的「${profile.wifiSsid}」"
            }
        }
        if (profile.wifiOnly && !isOnWifi(context)) return "已跳过：当前不是 Wi-Fi 网络"
        if (profile.chargingOnly && !isCharging(context)) return "已跳过：当前未充电"
        return null
    }

    fun isOnWifi(context: Context): Boolean {
        val manager = context.getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as? ConnectivityManager ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun isCharging(context: Context): Boolean {
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            ?: return false
        return manager.isCharging
    }
}
