package com.dsh.photobak.engine

import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.FileLog
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.domain.path.RemotePath
import com.dsh.photobak.domain.plan.SpacePlanner
import com.dsh.photobak.util.DedupLedger
import com.dsh.photobak.util.DirListing
import com.dsh.photobak.util.Formats
import com.dsh.photobak.util.HistoryPolicy
import com.dsh.photobak.util.IndexScope
import com.dsh.photobak.util.RemoteVerifier
import com.dsh.photobak.util.SmbErrors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/**
 * v2 备份引擎编排器：把 v1 `BackupEngine.execute` 的 769 行单函数拆成显式步骤。
 *
 * 流程（与 v1.7.1 行为等价）：
 * 1. [预检] 任务配置 → 连接信息 → 触发条件
 * 2. [扫描] 相册/目录 → 空结果/失效相册判定 → 暂停检查点
 * 3. [计划] 增量切分（索引）→ [resolveTombstones] 去重台账 tombstone
 * 4. [校验] [verifyRemote] 远端按目录对账（缺失项重传）→ 暂停检查点
 * 5. [空轮] 无待备份项 → 直接去重 → 按 [HistoryPolicy] 决定是否写历史
 * 6. [上传] 时长切片 → [spacePrecheck] 空间预检 → [runUploadPhase] 串行/并行波
 * 7. [收尾] 尾部去重 [finalizeDedup] → 状态/文案 → 历史/明细/事件
 *
 * 分层边界：本类与整个 `engine` 包只依赖纯 JVM 类型（经 [EngineDeps] 端口注入），
 * 不引用任何 Android 类型与进程级 `object`；暂停/停止检查点为挂起点。
 */
private sealed interface Tombstones {
    data class Resolved(val keys: Set<String>) : Tombstones
    data class Failed(val message: String) : Tombstones
}

private class DedupeResult(val aborted: Boolean, val deduped: Int)

class BackupRunner(private val deps: EngineDeps) {

    suspend fun run(
        profile: BackupProfile,
        connection: SmbConnection,
        trigger: String,
        forceAll: Boolean = false,
        checkTriggerConditions: Boolean = true,
        onProgress: ((EngineProgress) -> Unit)? = null,
    ): EngineOutcome = withContext(deps.ioDispatcher) {
        Run(profile, connection, trigger, forceAll, checkTriggerConditions, onProgress).execute()
    }

    private inner class Run(
        val profile: BackupProfile,
        val connection: SmbConnection,
        val trigger: String,
        val forceAll: Boolean,
        val checkTriggerConditions: Boolean,
        val onProgress: ((EngineProgress) -> Unit)?,
    ) {

        var record = BackupRecord(
            id = UUID.randomUUID().toString(),
            profileId = profile.id,
            profileName = profile.name.ifBlank { "未命名任务" },
            sourceLabel = profile.displaySource,
            targetPath = profile.targetText(connection),
            trigger = trigger,
            startedAt = deps.clock(),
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

        var client: EngineSmb? = null
        var share: String = connection.share

        /** 本轮刚写上去的远端路径（相对共享根，已归一化）。去重时不能删它们。 */
        val justUploaded = HashSet<String>()
        var dedupSkipped = 0
        val tombstoned = HashSet<String>()
        lateinit var index: EngineIndex

        var uploaded = 0
        var failed = 0
        var skipped = 0
        var bytes = 0L
        var resumedCount = 0
        var resumedBytes = 0L
        var spaceDeferred = 0
        var spaceFree: Long? = null
        var lastIndexFlushAt = 0L
        val cleanedPartDirs = HashSet<String>()

        // ------------------------------------------------------------------ 基础闭包

        private suspend fun checkpoint() {
            if (!deps.control.awaitResume()) throw RunAbortedException()
        }

        /** 传给阻塞式上传循环（每 128 KB 一次）的检查点：把挂起等待桥接为阻塞等待。 */
        private fun blockingCheckpoint() {
            val resumed = runBlocking { deps.control.awaitResume() }
            if (!resumed) throw RunAbortedException()
        }

        private fun writeHistory(target: BackupRecord, action: String) {
            val ok = try {
                if (recordPersisted) deps.history.update(target) else deps.history.add(target)
                true
            } catch (t: Throwable) {
                deps.log("历史记录${action}失败：${t.javaClass.simpleName} ${t.message}")
                false
            }
            if (ok) recordPersisted = true
        }

        private fun appendFileLogs() {
            try {
                deps.fileLogs.appendAll(ArrayList(fileLogs))
            } catch (t: Throwable) {
                deps.log("逐文件明细写入失败：${t.javaClass.simpleName} ${t.message}")
            }
        }

        private fun flushIndex() {
            try {
                index.flush()
            } catch (t: Throwable) {
                deps.log("增量索引写入失败：${t.javaClass.simpleName} ${t.message}")
            }
        }

        /** 索引落盘节流：最多每 [INDEX_FLUSH_INTERVAL_MS] 一次，避免每文件全量重写造成 O(n²)。 */
        private fun flushIndexThrottled() {
            val now = deps.clock()
            if (lastIndexFlushAt != 0L && now - lastIndexFlushAt < INDEX_FLUSH_INTERVAL_MS) return
            lastIndexFlushAt = now
            flushIndex()
        }

        private fun notifyEditedDuringRun() {
            val latest = try {
                deps.findProfile(profile.id)
            } catch (t: Throwable) {
                null
            }
            when {
                latest == null -> deps.log(
                    "任务「${profile.name}」已在本次执行期间被删除；本次执行未被中断，结果仍保留在历史记录中"
                )
                IndexScope.executionChanged(profile, latest) -> deps.log(
                    "任务「${latest.name}」的配置在本次执行期间被修改；本次按开始时的配置完成，修改在下次执行生效"
                )
            }
        }

        private fun finish(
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
        ): EngineOutcome {
            // 先清掉实时状态：界面订阅到 null 就会把进度条收起、回到"上次备份"
            deps.tracker.finish()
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
                finishedAt = deps.clock(),
            )
            record = done
            if (recordHistory) {
                writeHistory(done, "更新")
                if (fileLogs.isNotEmpty()) appendFileLogs()
            }
            deps.log(shownMessage)
            notifyEditedDuringRun()
            deps.onFinished()
            return EngineOutcome(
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

        /** 首次真正需要联远端时才建连接：无新文件且校验失败时不该报"连接失败"。 */
        private fun openClient(): EngineSmb {
            client?.let { return it }
            val created = deps.smbFactory()
            val resolved = created.resolveShare()
            if (resolved != connection.share) {
                deps.saveShare(resolved)
                record = record.copy(targetPath = profile.targetText(connection.copy(share = resolved)))
                // 还没落过记录时先只改内存里的 record：本轮若是自动空轮次，最终不会写历史
                if (recordPersisted) writeHistory(record, "更新")
            }
            share = resolved
            client = created
            return created
        }

        // ------------------------------------------------------------------ 步骤：去重台账 tombstone

        /**
         * 去重台账 tombstone：远端某副本被去重删掉后，对应任务下一轮会把它当"缺失/新文件"
         * 重传，去重又删掉另一份，如此往复。这里在上传前先找出「目标落点已被去重删除、
         * 且保留副本仍在」的文件：写入索引并跳过本轮上传，从根上断开循环。
         */
        private fun resolveTombstones(files: List<EngineFile>): Tombstones {
            if (forceAll) return Tombstones.Resolved(emptySet())
            val ledgerEntries = deps.ledger.list()
            if (ledgerEntries.isEmpty()) return Tombstones.Resolved(emptySet())

            // 台账建一次哈希索引：把 O(文件数 × 台账条数) 降为 O(1) 查询
            val matcher = DedupLedger.Matcher.of(ledgerEntries)
            val candidates = ArrayList<Pair<String, DedupLedger.Entry>>()
            for (file in files) {
                val dest = RemotePath.destination(
                    profile.remoteDir, profile.layout, file.lastModified, file.remoteName()
                )
                val entry = matcher.match(dest, file.size) ?: continue
                candidates += file.indexKey to entry
            }
            if (candidates.isEmpty()) return Tombstones.Resolved(emptySet())

            // 探测失败（连不上服务器/查询异常）标记为未确认，绝不按「保留副本还在」
            // 处理：否则会把一次根本没执行的备份伪装成成功。
            val verdicts = DedupLedger.inspect(candidates) { entry ->
                openClient().exists(share, entry.keeperPath)
            }
            val keys = LinkedHashSet<String>()
            val dead = ArrayList<String>()
            var unverified: DedupLedger.Verdict.Unverified? = null
            for (verdict in verdicts) {
                when (verdict) {
                    is DedupLedger.Verdict.KeepSkipped -> keys += verdict.key
                    is DedupLedger.Verdict.Revoke -> dead += verdict.deletedPath
                    is DedupLedger.Verdict.Unverified -> if (unverified == null) unverified = verdict
                }
            }
            if (dead.isNotEmpty()) {
                runCatching { deps.ledger.remove(dead) }
                    .onFailure { deps.log("去重台账清理失败：${it.message}") }
            }
            val failedVerdict = unverified
            if (failedVerdict != null) {
                deps.log("去重台账核对失败：${failedVerdict.deletedPath}（${failedVerdict.reason}），本轮按失败处理")
                return Tombstones.Failed("去重台账核对失败，无法确认重复副本状态：${failedVerdict.reason}")
            }
            if (keys.isNotEmpty()) {
                // 写进索引，保证下轮仍由台账判定，而不是被当成新文件
                keys.forEach { index.add(it) }
                flushIndex()
                dedupSkipped = keys.size
                deps.log("去重保留：$dedupSkipped 项重复副本已保留在其它目录，本轮不重复上传")
            }
            return Tombstones.Resolved(keys)
        }

        // ------------------------------------------------------------------ 步骤：远端对账

        /**
         * 远端按目录对账：索引只记「我传过」，远端却是用户能直接删的目录。
         * 台账判定为"重复副本保留在其它目录"的文件不算缺失，不参与本次核对。
         * @return 需要重新上传的文件（同时已从索引摘除并 flush）
         */
        private suspend fun verifyRemote(indexed: List<EngineFile>, tombstoned: Set<String>): List<EngineFile> {
            val verifyTargets = indexed.filterNot { it.indexKey in tombstoned }
            if (verifyTargets.isEmpty()) return emptyList()

            val entries = verifyTargets.map {
                RemoteVerifier.Entry(it.indexKey, it.remoteName(), it.lastModified)
            }
            deps.tracker.phase(RunState.Phase.CHECK)
            val verified = try {
                val smb = openClient()
                // 并行预取各目录（最多 listConcurrency 路）：分层布局常几十个目录
                RemoteVerifier.verifyAllSuspend(entries, profile.remoteDir, profile.layout) { dirs ->
                    val list = dirs.toList()
                    coroutineScope {
                        val semaphore = Semaphore(deps.listConcurrency.coerceAtLeast(1))
                        val results = list.map { dir ->
                            async {
                                semaphore.withPermit {
                                    runCatching { smb.listFileNames(share, dir) }
                                        .getOrDefault(DirListing.Unknown)
                                }
                            }
                        }.awaitAll()
                        list.indices.associate { list[it] to results[it] }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                // 连不上/权限异常时沿用旧判断：宁可这轮少传，也不要误判成
                // "远端全没了"而在 RENAME 策略下把照片再复制一份。
                deps.log("远端校验失败，按本地记录判断增量：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
                null
            }

            if (verified == null) return emptyList()
            if (verified.missingKeys.isEmpty()) {
                if (verified.unverifiedDirs == 0) {
                    deps.log("远端校验：${verifyTargets.size} 项均在位")
                }
                return emptyList()
            }
            val lost = verified.missingKeys.toSet()
            val remoteMissing = verifyTargets.filter { it.indexKey in lost }
            remoteMissing.forEach { index.remove(it.indexKey) }
            flushIndex()
            deps.log(
                "远端校验：本地记录 ${verifyTargets.size} 项，${remoteMissing.size} 项在远端已不存在，重新上传" +
                    if (verified.remoteMissing) "（目标目录为空或不存在）" else ""
            )
            return remoteMissing
        }

        // ------------------------------------------------------------------ 步骤：空间预检与切片

        private fun spacePrecheck(smb: EngineSmb, planned: List<EngineFile>, batchId: String): List<EngineFile> {
            // 上传前空间预检：放不下的文件标「空间不足，待下次」，不传一半失败。
            // 查询失败/服务器不返回（<=0）时直接跳过预检，绝不把「查不到」当「没空间」。
            val free = runCatching { smb.availableBytes(share) }.getOrNull()
            if (free == null || free <= 0L) return planned
            spaceFree = free
            val plan = SpacePlanner.plan(planned.map { it.size }, free)
            if (plan.deferred.isEmpty()) {
                deps.log(
                    "空间预检：远端剩余 ${Formats.size(free)}，本批需要 ${Formats.size(plan.requiredBytes)}，空间充足"
                )
                return planned
            }
            spaceDeferred = plan.deferred.size
            deps.log("空间预检：远端剩余 ${Formats.size(free)}，$spaceDeferred 项因空间不足留待下次")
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
            return plan.accepted.map { planned[it] }
        }

        // ------------------------------------------------------------------ 步骤：上传

        private suspend fun runUploadPhase(smb: EngineSmb, batch: List<EngineFile>): Boolean {
            val progress = ProgressTracker(batch.size, deps.tracker, deps.clock, onProgress, deps.log)
            val pipeline = UploadPipeline(
                smb = smb,
                share = share,
                profile = profile,
                batch = batch,
                progress = progress,
                checkpoint = { checkpoint() },
                blockingCheckpoint = { blockingCheckpoint() },
                retryDelay = { deps.delayMs(it) },
                log = deps.log,
                beforeFile = { file -> cleanupParts(smb, relativeDirOf(file)) },
            )
            val aborted = pipeline.run { result -> applyResult(result) }

            if (resumedCount > 0) {
                deps.log("断点续传：$resumedCount 个文件共续传 ${Formats.size(resumedBytes)}")
            }
            flushIndex()
            return aborted
        }

        // ------------------------------------------------------------------ 步骤：尾部去重

        private suspend fun finalizeDedup(abortedIn: Boolean, remaining: Int): DedupeResult {
            if (abortedIn) {
                deps.log("备份已停止：已上传 $uploaded 项，剩余 $remaining 项留待下次")
                return DedupeResult(aborted = true, deduped = 0)
            }
            return try {
                if (remaining == 0) {
                    // 传完再比对：这样"刚补传的那份"按最新时间参与保留判定，不会先删后传。
                    // 只在最后一轮做：单次上限把一批切成多轮时，没必要每轮都扫一遍整棵树。
                    DedupeResult(aborted = false, deduped = dedupOnce())
                } else {
                    if (profile.dedup) {
                        deps.log("去重：本轮还有 $remaining 项待传，留到最后一轮再比对")
                    }
                    DedupeResult(aborted = false, deduped = 0)
                }
            } catch (a: RunAbortedException) {
                DedupeResult(aborted = true, deduped = 0)
            }
        }

        /**
         * 去重的执行壳：只负责开关与异常兜底，判定规则在 domain 层。
         * 本轮实际删掉的副本先在内存累积，结束后一次性落盘；即使中途异常也写台账。
         */
        private suspend fun dedupOnce(): Int {
            // 暂停中不要开始新一轮远端扫描；被中止时直接向外抛，交给本轮收尾
            checkpoint()
            if (!profile.dedup) return 0
            val deleted = ArrayList<DedupLedger.Delete>()
            return try {
                val smb = openClient()
                DedupRunner(
                    smb = smb,
                    share = share,
                    profile = profile,
                    justUploaded = justUploaded,
                    clock = deps.clock,
                    log = deps.log,
                    onPhase = { deps.tracker.phase(RunState.Phase.DEDUP) },
                    checkpoint = { checkpoint() },
                    dedupPending = deps.dedupPending,
                    onBlocked = { count -> dedupPendingBlocked = count },
                    onDeleted = { item, recycledTo ->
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
                        // 记台账：被删副本所属任务下一轮不能再把它当"缺失"补传回来
                        deleted += DedupLedger.Delete(
                            deletedPath = item.path,
                            keeperPath = item.keeperPath,
                            size = item.size,
                            at = deps.clock(),
                        )
                    },
                ).run()
            } catch (a: RunAbortedException) {
                throw a
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                // 去重是附加能力：删不掉就下一轮再来，不能让整次备份记成失败
                deps.log("去重失败：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
                0
            } finally {
                // 即使中途异常/取消，已经删掉的文件也要记进台账，否则下轮会被当成缺失重传
                if (deleted.isNotEmpty()) {
                    try {
                        deps.ledger.recordDeletes(deleted)
                    } catch (t: Throwable) {
                        val reason = "${t.javaClass.simpleName} ${t.message ?: ""}".trim()
                        dedupLedgerWriteError = reason
                        deps.log("去重台账写入失败（${deleted.size} 条）：$reason")
                    }
                }
            }
        }

        // ------------------------------------------------------------------ 结果落账

        private fun fileLog(
            batchId: String,
            profileId: String,
            file: EngineFile,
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

        private fun applyResult(result: UploadTaskResult) {
            val file = result.file
            val error = result.error
            if (error != null) {
                if (error is CancellationException) throw error
                failed++
                val friendly = SmbErrors.describe(error)
                deps.log("✗ ${file.displayName}：${friendly.text}（${friendly.detail}）".trim())
                fileLogs += fileLog(
                    record.id, profile.id, file, file.remoteName(), FileAction.FAILED, friendly.text
                )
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
                    // outcome.remotePath 已是相对共享根的完整路径，不能再拼 profile.remoteDir
                    justUploaded += DedupLedger.normalize(outcome.remotePath)
                    flushIndexThrottled()
                    deps.log(
                        "✓ ${outcome.remotePath}（${file.sizeText()}）" +
                            if (outcome.resumedFrom > 0L) "，断点续传 ${Formats.size(outcome.resumedFrom)}" else ""
                    )
                    fileLogs += fileLog(record.id, profile.id, file, outcome.remotePath, FileAction.UPLOADED)
                }

                FileAction.SKIPPED -> {
                    skipped++
                    // 跳过也写索引：远端已有该文件，重复探测没有意义
                    index.add(file.indexKey)
                    deps.log("– ${file.displayName}：${outcome.message}")
                    fileLogs += fileLog(
                        record.id, profile.id, file, outcome.remotePath, FileAction.SKIPPED, outcome.message
                    )
                }

                FileAction.FAILED -> {
                    failed++
                    fileLogs += fileLog(
                        record.id, profile.id, file, outcome.remotePath, FileAction.FAILED, outcome.message
                    )
                }

                // 去重是本类自己的动作，upload() 不会返回它；DEFERRED 在空间预检阶段已记明细
                FileAction.DEDUP, FileAction.DEFERRED -> Unit
            }
        }

        private fun relativeDirOf(file: EngineFile): String =
            RemotePath.join(profile.remoteDir, RemotePath.subDir(profile.layout, file.lastModified))

        /** 每个目标目录每轮只清一次过期 .part，避免每个文件都多一次列目录往返。 */
        private fun cleanupParts(smb: EngineSmb, dir: String) {
            if (!cleanedPartDirs.add(dir.lowercase(Locale.US))) return
            runCatching { smb.cleanupStaleParts(share, dir, STALE_PART_AGE_MS, deps.clock()) }
                .onSuccess {
                    if (it > 0) {
                        deps.log("已清理 $it 个超过 7 天的残留 .part 临时文件（${dir.ifBlank { "共享根目录" }}）")
                    }
                }
        }

        // ------------------------------------------------------------------ 主流程

        suspend fun execute(): EngineOutcome {
            return try {
                deps.log(
                    "开始备份「${record.profileName}」（触发：$trigger${if (forceAll) "，全量" else ""}）"
                )
                deps.tracker.start(profile.id, record.profileName)
                runSteps()
            } catch (a: RunAbortedException) {
                // 停止/暂停期间后台服务被关闭：本轮按已停止收尾（已上传的索引已落盘）
                finish(
                    BackupStatus.SKIPPED,
                    deps.control.stopMessage(),
                    aborted = true,
                )
            } catch (c: CancellationException) {
                record = record.copy(
                    status = BackupStatus.SKIPPED,
                    message = "任务已取消",
                    finishedAt = deps.clock(),
                )
                writeHistory(record, "更新")
                throw c
            } catch (s: SecurityException) {
                // MediaStore 查询缺 READ_MEDIA_* 权限时抛这个，给出可操作的处置方式
                finish(
                    BackupStatus.FAILED,
                    "缺少读取相册权限，请在系统设置里授权后重试，或改用「选择目录」",
                )
            } catch (t: Throwable) {
                // 捕获 Throwable：jcifs-ng 在部分机型上初始化会抛 NoClassDefFoundError
                // 这类 Error，漏出去会直接终止进程（用户看到的就是"闪退"）。
                val friendly = SmbErrors.describe(t)
                deps.log("备份失败详情：${friendly.detail}")
                finish(
                    BackupStatus.FAILED,
                    "备份失败：${friendly.text}",
                )
            }
        }

        /** 主流程 7 步：任何一步提前收尾时直接返回该步的 [EngineOutcome]。 */
        private suspend fun runSteps(): EngineOutcome {
            preflightOrFinish()?.let { return it }

            // ---- 2. 扫描 ----
            deps.tracker.phase(RunState.Phase.SCAN)
            deps.log("正在扫描${if (profile.sourceKind == SourceKind.ALBUM) "相册" else "源目录"}…")
            val files = deps.scan(profile)
            scanEmptyOrFinish(files)?.let { return it }
            // 扫描期间用户可能已点了暂停：在进入远端校验/上传前停住
            checkpoint()

            // ---- 3. 计划：增量切分 + 去重台账 ----
            index = deps.indexFactory(profile)
            val indexed = if (forceAll) emptyList() else files.filter { index.contains(it.indexKey) }
            val fresh = if (forceAll) files else files.filterNot { index.contains(it.indexKey) }
            when (val tombstones = resolveTombstones(files)) {
                is Tombstones.Failed -> return finish(BackupStatus.FAILED, tombstones.message)
                is Tombstones.Resolved -> {
                    tombstoned.clear()
                    tombstoned += tombstones.keys
                }
            }

            // ---- 4. 远端校验 ----
            val remoteMissing = verifyRemote(indexed, tombstoned)
            // 停止/暂停检查点：远端校验可能扫很多目录，用户此时点停止要尽快退出
            checkpoint()
            val pending = if (forceAll) files else fresh.filterNot { it.indexKey in tombstoned } + remoteMissing
            deps.log(
                "扫描 ${files.size} 项，待备份 ${pending.size} 项" +
                    if (forceAll) "（全量模式，忽略增量索引）" else ""
            )

            // ---- 5. 空轮 ----
            if (pending.isEmpty()) return finishEmptyRound(files)

            // ---- 6. 上传：切片 → 空间预检 → 串行/并行波 ----
            // 真的要开始处理文件了：先把「进行中」记录落盘，进程被杀时界面能识别为已中断
            if (!recordPersisted) writeHistory(record, "写入")
            val smb = openClient()
            // 全量模式一次处理完：它不吃增量索引，若也按单次上限切片，每轮都会从
            // pending 头部取同样几个文件，永远推不动。非全量走切片，靠索引推进。
            val planned = if (forceAll) pending else pending.take(profile.maxPerRun.coerceAtLeast(1))
            val batch = spacePrecheck(smb, planned, record.id)
            logBatch(batch)
            var aborted = runUploadPhase(smb, batch)

            // ---- 7. 收尾：尾部去重 → 状态/文案 ----
            val remaining = pending.size - uploaded - skipped - failed
            val dedupe = finalizeDedup(aborted, remaining)
            aborted = dedupe.aborted
            val deduped = dedupe.deduped
            return finish(
                status = resolveStatus(aborted),
                message = buildResultMessage(aborted, remaining, deduped),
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
        }

        /** 第 1 步预检：配置 / 连接 / 触发条件；需提前收尾时返回结果，否则 null。 */
        private fun preflightOrFinish(): EngineOutcome? {
            if (!profile.isValid) {
                return finish(
                    BackupStatus.SKIPPED,
                    if (profile.sourceKind == SourceKind.ALBUM) {
                        "任务配置不完整：请先选择要备份的相册"
                    } else {
                        "任务配置不完整：请先选择源目录"
                    },
                )
            }
            if (!connection.isValid) {
                return finish(BackupStatus.FAILED, "连接信息不完整：服务器、共享名、用户名不能为空")
            }
            val blocked = deps.checkConditions(profile) ?: return null
            if (checkTriggerConditions) return finish(BackupStatus.SKIPPED, blocked)
            // 手动执行不看触发条件：留下明确日志便于事后解释
            deps.log("手动执行：$blocked（本次忽略触发条件）")
            return null
        }

        /** 扫描为空时的收尾：相册失效按失败提示，否则按「没有可备份项」跳过。 */
        private fun scanEmptyOrFinish(files: List<EngineFile>): EngineOutcome? {
            if (files.isEmpty() && profile.sourceKind == SourceKind.ALBUM &&
                !deps.albumExists(profile)
            ) {
                // 相册被删/改名/存储重挂载后 bucketId 会失效，必须给出可操作的提示
                return finish(
                    BackupStatus.FAILED,
                    "相册「${profile.albumName}」不存在或无法访问，请重新选择相册",
                )
            }
            if (files.isEmpty()) {
                val what = if (profile.includeVideos) "图片/视频" else "图片"
                val where = if (profile.sourceKind == SourceKind.ALBUM) "相册" else "源目录"
                return finish(BackupStatus.SKIPPED, "${where}内没有可备份的${what}")
            }
            return null
        }

        /** 空轮收尾：先做一次去重（上轮限流/中断可能留下重复副本），再按 [HistoryPolicy] 决定是否写历史。 */
        private suspend fun finishEmptyRound(files: List<EngineFile>): EngineOutcome {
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

        /** 本轮处理项数 >1 时的开工日志（含并行提示）。 */
        private fun logBatch(batch: List<EngineFile>) {
            if (batch.size <= 1) return
            deps.log(
                "本轮处理 ${batch.size} 项，共 ${Formats.size(batch.sumOf { it.size })}" +
                    if (profile.parallelUpload && batch.any { isSmallForParallel(it) }) {
                        "（小文件最多 ${UploadPipeline.PARALLEL_WORKERS} 路并行）"
                    } else {
                        ""
                    }
            )
        }

        private fun resolveStatus(aborted: Boolean): BackupStatus = when {
            aborted -> BackupStatus.SKIPPED
            // 空间不足导致一项都没处理：不算失败，明确归到「已跳过」
            failed == 0 && uploaded == 0 && skipped == 0 && spaceDeferred > 0 -> BackupStatus.SKIPPED
            failed == 0 -> BackupStatus.SUCCESS
            uploaded == 0 && skipped == 0 -> BackupStatus.FAILED
            else -> BackupStatus.PARTIAL
        }

        /** 本轮结果文案：中止/正常两套口径，与 v1.7.1 逐段一致。 */
        private fun buildResultMessage(aborted: Boolean, remaining: Int, deduped: Int): String =
            if (aborted) {
                buildString {
                    append(deps.control.stopMessage())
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
    }

    companion object {
        /** 残留 .part 超过这么久没有修改才清理，避免误删正在续传的临时文件。 */
        const val STALE_PART_AGE_MS = 7L * 24 * 60 * 60 * 1000

        /** 上传过程中索引落盘的最小间隔：避免每文件/每波全量重写索引造成 O(n²) 写放大。 */
        const val INDEX_FLUSH_INTERVAL_MS = 5_000L

        fun isSmallForParallel(file: EngineFile): Boolean =
            file.size in 1L until UploadPipeline.SMALL_FILE_LIMIT
    }
}
