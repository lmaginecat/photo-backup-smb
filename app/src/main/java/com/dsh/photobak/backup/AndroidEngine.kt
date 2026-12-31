package com.dsh.photobak.backup

import android.content.Context
import android.net.Uri
import com.dsh.photobak.appContainer
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupIndex
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.DedupPendingStore
import com.dsh.photobak.data.DedupStore
import com.dsh.photobak.data.FileLog
import com.dsh.photobak.data.FileLogStore
import com.dsh.photobak.data.HistoryStore
import com.dsh.photobak.data.Layout
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.data.SourceFile
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.domain.schedule.ScheduleWindow
import com.dsh.photobak.engine.EngineDedupPending
import com.dsh.photobak.engine.EngineDeps
import com.dsh.photobak.engine.EngineFile
import com.dsh.photobak.engine.EngineFileLogs
import com.dsh.photobak.engine.EngineHistory
import com.dsh.photobak.engine.EngineIndex
import com.dsh.photobak.engine.EngineLedger
import com.dsh.photobak.engine.EngineSmb
import com.dsh.photobak.engine.RunControl
import com.dsh.photobak.engine.RunTracker
import com.dsh.photobak.scan.AlbumScanner
import com.dsh.photobak.scan.SourceScanner
import com.dsh.photobak.smb.RemoteScan
import com.dsh.photobak.smb.SmbClient
import com.dsh.photobak.smb.SmbEntry
import com.dsh.photobak.smb.UploadResult
import com.dsh.photobak.util.DedupLedger
import com.dsh.photobak.util.DedupPending
import com.dsh.photobak.util.DirListing
import com.dsh.photobak.util.IndexScope
import com.dsh.photobak.util.WifiSsid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import java.time.LocalDateTime

/**
 * 生产适配层：把 Android 世界（Context / SmbClient / Store / 容器持有的 [RunCoordinator]）
 * 桥接到纯 JVM 的 `engine` 端口上。
 *
 * 端口实现保持 v1 语义不变；`BackupEngine` 只负责持锁与转接，不再包含流程逻辑。
 * P4 起运行状态与暂停控制来自 `App.container.run`（可注入、可多实例），
 * 本文件不再引用任何进程级可变单例。
 */

internal class AndroidEngineSmb(
    context: Context,
    connection: SmbConnection,
    log: (String) -> Unit = {},
) : EngineSmb {

    private val resolver = context.applicationContext.contentResolver
    private val client = SmbClient(connection, log)

    override fun resolveShare(): String = client.resolveShare()

    override fun exists(share: String, path: String): Boolean = client.exists(share, path)

    override fun listFileNames(share: String, dir: String): DirListing = client.listFileNames(share, dir)

    override fun scanFiles(share: String, root: String): RemoteScan = client.scanFiles(share, root)

    override fun availableBytes(share: String): Long? = client.availableBytes(share)

    override fun cleanupStaleParts(share: String, dir: String, maxAgeMs: Long, now: Long): Int =
        client.cleanupStaleParts(share, dir, maxAgeMs, now)

    override fun moveFile(share: String, from: String, to: String) = client.moveFile(share, from, to)

    override fun deleteFile(share: String, path: String) = client.deleteFile(share, path)

    override fun dirExists(share: String, path: String): Boolean = client.dirExists(share, path)

    override fun listDirs(share: String, path: String): List<SmbEntry> = client.listDirs(share, path)

    override fun deleteTree(share: String, path: String) = client.deleteTree(share, path)

    override fun upload(
        file: EngineFile,
        share: String,
        remoteBase: String,
        layout: Layout,
        policy: ConflictPolicy,
        onBytes: ((Long) -> Unit)?,
        checkpoint: (() -> Unit)?,
    ): UploadResult {
        val source = SourceFile(
            uri = Uri.parse(file.uri),
            displayName = file.displayName,
            size = file.size,
            lastModified = file.lastModified,
            relativePath = file.relativePath,
            isVideo = file.isVideo,
        )
        return client.upload(
            file = source,
            share = share,
            remoteBase = remoteBase,
            layout = layout,
            policy = policy,
            resolver = resolver,
            onBytes = onBytes,
            checkpoint = checkpoint,
        )
    }
}

/** 增量索引适配：内存 map/`dirty`/5s 节流语义保留在 [BackupIndex] 内部。 */
internal class AndroidEngineIndex(private val index: BackupIndex) : EngineIndex {
    override fun contains(key: String): Boolean = index.contains(key)
    override fun add(key: String, sha256: String?) = index.add(key, sha256)
    override fun remove(key: String) = index.remove(key)
    override fun flush() = index.flush()
}

internal class AndroidEngineLedger(private val store: DedupStore) : EngineLedger {
    override fun list(): List<DedupLedger.Entry> = store.list()
    override fun recordDeletes(deletes: List<DedupLedger.Delete>) = store.recordDeletes(deletes)
    override fun remove(deletedPaths: Collection<String>) = store.remove(deletedPaths)
}

/** 实时状态适配：把引擎的进度事件写进容器持有的 [RunCoordinator]。 */
internal class CoordinatorTracker(private val run: RunCoordinator) : RunTracker {
    override fun start(profileId: String, profileName: String) = run.start(profileId, profileName)

    override fun phase(phase: RunState.Phase) = run.phase(phase)

    override fun beginFile(index: Int, total: Int, name: String, size: Long) =
        run.beginFile(index, total, name, size)

    override fun bytes(done: Long) = run.bytes(done)

    override fun parallel(
        index: Int,
        total: Int,
        name: String,
        bytesDone: Long,
        bytesTotal: Long,
        reset: Boolean,
    ) = run.parallel(index, total, name, bytesDone, bytesTotal, reset)

    override fun finish() = run.finish()
}

/** 暂停/停止适配：`awaitResume` 直接挂起在 [PauseController] 上，不再阻塞线程。 */
internal class CoordinatorControl(private val run: RunCoordinator) : RunControl {
    override suspend fun awaitResume(): Boolean = run.awaitResume()
    override fun stopMessage(): String = run.stopMessage()
    override fun finish() = run.finish()
    override val stopLatched: Boolean get() = run.isStopLatched
}

/** 触发条件判定（定时窗口 / 绑定 Wi-Fi / 仅 Wi-Fi / 仅充电），与 v1 逐条一致。 */
internal fun checkConditions(context: Context, profile: BackupProfile): String? {
    if (profile.scheduleEnabled) {
        val days = ScheduleWindow.parseDays(profile.scheduleDays)
        if (!ScheduleWindow.inWindow(
                LocalDateTime.now(), days, profile.scheduleStartMinute, profile.scheduleWindowHours
            )
        ) {
            return "已跳过：不在定时窗口内（${
                ScheduleWindow.describe(days, profile.scheduleStartMinute, profile.scheduleWindowHours)
            }）"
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
    if (profile.wifiOnly && !BackupEngine.isOnWifi(context)) return "已跳过：当前不是 Wi-Fi 网络"
    if (profile.chargingOnly && !BackupEngine.isCharging(context)) return "已跳过：当前未充电"
    return null
}

private fun scanToEngine(
    context: Context,
    profile: BackupProfile,
    log: (String) -> Unit,
): List<EngineFile> {
    val files: List<SourceFile> = when (profile.sourceKind) {
        SourceKind.ALBUM -> AlbumScanner(context, log).scan(profile.albumId, profile.includeVideos)
        SourceKind.FOLDER -> SourceScanner(context, log).scan(
            Uri.parse(profile.sourceTreeUri), profile.includeVideos
        )
    }
    return files.map {
        EngineFile(
            uri = it.uri.toString(),
            displayName = it.displayName,
            size = it.size,
            lastModified = it.lastModified,
            relativePath = it.relativePath,
            isVideo = it.isVideo,
        )
    }
}

/**
 * 组装一次执行所需的全部端口。
 * 每份任务的 [connection] 是启动时的快照（共享名解析结果通过 `saveShare` 回写）。
 */
internal fun buildAndroidEngineDeps(context: Context, connection: SmbConnection): EngineDeps {
    val app = context.applicationContext
    val run = app.appContainer.run
    val logs = app.appContainer.logs
    val emitLog: (String) -> Unit = { message -> logs.log(message) }
    return EngineDeps(
        smbFactory = { AndroidEngineSmb(app, connection, emitLog) },
        indexFactory = { profile ->
            AndroidEngineIndex(BackupIndex(app, profile.id, IndexScope.of(profile), emitLog))
        },
        ledger = AndroidEngineLedger(DedupStore(app, emitLog)),
        history = object : EngineHistory {
            override fun add(record: BackupRecord) { HistoryStore(app).add(record) }
            override fun update(record: BackupRecord) { HistoryStore(app).update(record) }
        },
        fileLogs = object : EngineFileLogs {
            override fun appendAll(logs: List<FileLog>) { FileLogStore(app, emitLog).appendAll(logs) }
        },
        dedupPending = object : EngineDedupPending {
            override fun consumeApproval(profileId: String, count: Int, now: Long): Boolean =
                DedupPendingStore(app, emitLog).consumeApproval(profileId, count, now)

            override fun save(pending: DedupPending) {
                DedupPendingStore(app, emitLog).save(pending)
            }
        },
        scan = { profile -> scanToEngine(app, profile, emitLog) },
        albumExists = { profile -> AlbumScanner(app, emitLog).albumExists(profile.albumId) },
        checkConditions = { profile -> checkConditions(app, profile) },
        findProfile = { id ->
            try {
                ProfileStore(app).find(id)
            } catch (t: Throwable) {
                null
            }
        },
        saveShare = { resolved -> ConfigStore(app).saveConnection(connection.copy(share = resolved)) },
        tracker = CoordinatorTracker(run),
        control = CoordinatorControl(run),
        log = emitLog,
        onFinished = { app.appContainer.finished.notifyFinished() },
        clock = { System.currentTimeMillis() },
        delayMs = { ms -> delay(ms) },
        ioDispatcher = Dispatchers.IO,
    )
}
