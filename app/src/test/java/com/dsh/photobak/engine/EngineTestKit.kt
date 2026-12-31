package com.dsh.photobak.engine

import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.FileLog
import com.dsh.photobak.data.Layout
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.domain.path.RemotePath
import com.dsh.photobak.smb.RemoteScan
import com.dsh.photobak.smb.SmbEntry
import com.dsh.photobak.smb.UploadResult
import com.dsh.photobak.util.DedupLedger
import com.dsh.photobak.util.DedupPending
import com.dsh.photobak.util.DirListing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** 一次 [FakeEngineSmb.upload] 调用的现场记录。 */
class UploadCall(
    val file: EngineFile,
    val share: String,
    val remoteBase: String,
    val layout: Layout,
    val policy: ConflictPolicy,
    val onBytes: ((Long) -> Unit)?,
    val checkpoint: (() -> Unit)?,
    val order: Int,
)

/**
 * 内存假远端：上传/列表/去重扫描/空间/回收站全部可编排，记录调用与并发度。
 * 不碰 SMB、不碰 Android，用于驱动整个引擎。
 */
class FakeEngineSmb : EngineSmb {

    val calls = ArrayList<String>()
    val uploads: MutableList<UploadCall> = Collections.synchronizedList(ArrayList())
    val moved = ArrayList<Pair<String, String>>()
    val deletedPaths = ArrayList<String>()
    val deletedTrees = ArrayList<String>()
    val listDirsCalls = ArrayList<String>()
    val cleanupDirs = ArrayList<String>()

    var resolvedShare: String = "photo"
    var resolveShareCalls = 0
    var resolveShareError: Throwable? = null
    var existsFn: (String) -> Boolean = { false }
    var listFn: (String) -> DirListing = { DirListing.Unknown }
    var scanFn: (String) -> RemoteScan = { RemoteScan(emptyList(), 0, 0, false) }
    var availableBytesValue: Long? = null
    var availableBytesError: Throwable? = null
    var cleanupFn: (String, Long, Long) -> Int = { _, _, _ -> 0 }
    var cleanupError: Throwable? = null
    var moveError: (String) -> Throwable? = { null }
    var deleteError: (String) -> Throwable? = { null }
    var dirExistsFn: (String) -> Boolean = { false }
    var listDirsFn: (String) -> List<SmbEntry> = { emptyList() }
    var deleteTreeError: (String) -> Throwable? = { null }

    val active = AtomicInteger(0)
    val maxActive = AtomicInteger(0)
    var uploadDelayMs: Long = 0
    var uploadAction: (UploadCall) -> UploadResult = { defaultUpload(it) }

    override fun resolveShare(): String {
        resolveShareCalls++
        resolveShareError?.let { throw it }
        return resolvedShare
    }

    override fun exists(share: String, path: String): Boolean = existsFn(path)

    override fun listFileNames(share: String, dir: String): DirListing = listFn(dir)

    override fun scanFiles(share: String, root: String): RemoteScan {
        calls += "scan:$root"
        return scanFn(root)
    }

    override fun availableBytes(share: String): Long? {
        unavailableCheck()
        return availableBytesValue
    }

    private fun unavailableCheck() {
        availableBytesError?.let { throw it }
    }

    override fun cleanupStaleParts(share: String, dir: String, maxAgeMs: Long, now: Long): Int {
        cleanupDirs += dir
        cleanupError?.let { throw it }
        return cleanupFn(dir, maxAgeMs, now)
    }

    override fun moveFile(share: String, from: String, to: String) {
        moveError(from)?.let { throw it }
        moved += from to to
    }

    override fun deleteFile(share: String, path: String) {
        deleteError(path)?.let { throw it }
        deletedPaths += path
    }

    override fun dirExists(share: String, path: String): Boolean = dirExistsFn(path)

    override fun listDirs(share: String, path: String): List<SmbEntry> {
        listDirsCalls += path
        return listDirsFn(path)
    }

    override fun deleteTree(share: String, path: String) {
        deleteTreeError(path)?.let { throw it }
        deletedTrees += path
    }

    override fun upload(
        file: EngineFile,
        share: String,
        remoteBase: String,
        layout: Layout,
        policy: ConflictPolicy,
        onBytes: ((Long) -> Unit)?,
        checkpoint: (() -> Unit)?,
    ): UploadResult {
        require(share.isNotEmpty()) { "share 不能为空" }
        val call = UploadCall(file, share, remoteBase, layout, policy, onBytes, checkpoint, uploads.size)
        uploads += call
        val now = active.incrementAndGet()
        maxActive.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        try {
            if (uploadDelayMs > 0) Thread.sleep(uploadDelayMs)
            return uploadAction(call)
        } finally {
            active.decrementAndGet()
        }
    }

    companion object {
        fun defaultUpload(call: UploadCall): UploadResult {
            val dir = RemotePath.join(
                call.remoteBase, RemotePath.subDir(call.layout, call.file.lastModified)
            )
            return UploadResult(
                action = FileAction.UPLOADED,
                remotePath = RemotePath.join(dir, call.file.remoteName()),
                sha256 = "sha-" + call.file.displayName,
            )
        }
    }
}

class FakeIndex(initial: Map<String, String> = emptyMap()) : EngineIndex {
    val entries = LinkedHashMap(initial)
    val addedKeys = ArrayList<String>()
    var flushCount = 0
    var flushError: Throwable? = null

    override fun contains(key: String): Boolean = entries.containsKey(key)

    override fun add(key: String, sha256: String?) {
        addedKeys += key
        val hash = sha256?.trim().orEmpty()
        val existing = entries[key]
        if (existing == null) {
            entries[key] = hash
        } else if (hash.isNotEmpty() && existing != hash) {
            entries[key] = hash
        }
    }

    override fun remove(key: String) {
        entries.remove(key)
    }

    override fun flush() {
        flushCount++
        flushError?.let { throw it }
    }
}

class FakeLedger(initial: List<DedupLedger.Entry> = emptyList()) : EngineLedger {
    val entries = ArrayList(initial)
    val recorded = ArrayList<List<DedupLedger.Delete>>()
    val removed = ArrayList<Collection<String>>()
    var listError: Throwable? = null
    var recordError: Throwable? = null
    var removeError: Throwable? = null

    override fun list(): List<DedupLedger.Entry> {
        listError?.let { throw it }
        return entries.toList()
    }

    override fun recordDeletes(deletes: List<DedupLedger.Delete>) {
        recorded += deletes.toList()
        recordError?.let { throw it }
    }

    override fun remove(deletedPaths: Collection<String>) {
        removed += deletedPaths.toList()
        removeError?.let { throw it }
        val keys = deletedPaths.map(DedupLedger::normalize).toSet()
        entries.removeAll { DedupLedger.normalize(it.deletedPath) in keys }
    }
}

class FakeHistory : EngineHistory {
    val added = ArrayList<BackupRecord>()
    val updated = ArrayList<BackupRecord>()
    var addError: Throwable? = null
    var updateError: Throwable? = null
    val all: List<BackupRecord> get() = added + updated
    val last: BackupRecord? get() = all.lastOrNull()

    override fun add(record: BackupRecord) {
        addError?.let { throw it }
        added += record
    }

    override fun update(record: BackupRecord) {
        updateError?.let { throw it }
        updated += record
    }
}

class FakeFileLogs : EngineFileLogs {
    val batches = ArrayList<List<FileLog>>()
    var error: Throwable? = null
    val all: List<FileLog> get() = batches.flatten()

    override fun appendAll(logs: List<FileLog>) {
        error?.let { throw it }
        batches += logs.toList()
    }
}

class FakeDedupPending : EngineDedupPending {
    var approve: Boolean = false
    val approvalCalls = ArrayList<Pair<String, Int>>()
    val saved = ArrayList<DedupPending>()
    var saveError: Throwable? = null

    override fun consumeApproval(profileId: String, count: Int, now: Long): Boolean {
        approvalCalls += profileId to count
        return approve
    }

    override fun save(pending: DedupPending) {
        saveError?.let { throw it }
        saved += pending
    }
}

class FakeTracker : RunTracker {
    var starts = 0
    var lastStart: Pair<String, String>? = null
    val phases = ArrayList<RunState.Phase>()
    val beginFiles = ArrayList<String>()
    val bytesSeen = ArrayList<Long>()
    val parallels = ArrayList<String>()
    var finishes = 0

    override fun start(profileId: String, profileName: String) {
        starts++
        lastStart = profileId to profileName
    }

    override fun phase(phase: RunState.Phase) {
        phases += phase
    }

    override fun beginFile(index: Int, total: Int, name: String, size: Long) {
        beginFiles += "$index/$total|$name|$size"
    }

    override fun bytes(done: Long) {
        bytesSeen += done
    }

    override fun parallel(index: Int, total: Int, name: String, bytesDone: Long, bytesTotal: Long, reset: Boolean) {
        parallels += "$index/$total|$name|$bytesDone/$bytesTotal|${if (reset) "reset" else "tick"}"
    }

    override fun finish() {
        finishes++
    }
}

class FakeControl : RunControl {
    enum class S { RUNNING, PAUSED, ABORTED }

    private val state = MutableStateFlow(S.RUNNING)
    var stopMessageText = "已手动停止"
    var finishCalls = 0
    var stopLatchedFlag = false

    override suspend fun awaitResume(): Boolean {
        val current = state.value
        if (current == S.RUNNING) return true
        if (current == S.ABORTED) return false
        return state.first { it != S.PAUSED } == S.RUNNING
    }

    fun pause() {
        state.value = S.PAUSED
    }

    fun resume() {
        state.value = S.RUNNING
    }

    fun abort() {
        state.value = S.ABORTED
    }

    override fun stopMessage(): String = stopMessageText

    override fun finish() {
        finishCalls++
    }

    override val stopLatched: Boolean get() = stopLatchedFlag
}

/** 引擎测试装配：全部端口用假实现，时间与等待都可注入。 */
class EngineHarness(
    var profile: BackupProfile = defaultProfile(),
    var connection: SmbConnection = SmbConnection(host = "nas", share = "photo", user = "u", password = "p"),
) {
    val smb = FakeEngineSmb()
    var index = FakeIndex()
    val ledger = FakeLedger()
    val history = FakeHistory()
    val fileLogs = FakeFileLogs()
    val dedupPending = FakeDedupPending()
    val tracker = FakeTracker()
    val control = FakeControl()
    val logs = ArrayList<String>()
    val progress = ArrayList<EngineProgress>()
    var finishedCount = 0
    var now = 1_000_000L
    val delays = ArrayList<Long>()

    var files: List<EngineFile> = emptyList()
    var scanCalls = 0
    var scanError: Throwable? = null
    var listConcurrency = 4
    var albumExists = true
    var conditionBlock: String? = null
    var profileLookup: (String) -> BackupProfile? = { id -> if (id == profile.id) profile else null }
    var indexFactoryCalls = 0
    var smbFactoryCalls = 0
    val savedShares = ArrayList<String>()

    val deps: EngineDeps
        get() = EngineDeps(
            smbFactory = { smbFactoryCalls++; smb },
            indexFactory = { indexFactoryCalls++; index },
            ledger = ledger,
            history = history,
            fileLogs = fileLogs,
            dedupPending = dedupPending,
            scan = { scanCalls++; scanError?.let { throw it }; files },
            albumExists = { albumExists },
            checkConditions = { conditionBlock },
            findProfile = { id -> profileLookup(id) },
            saveShare = { savedShares += it },
            tracker = tracker,
            control = control,
            log = { logs += it },
            onFinished = { finishedCount++ },
            clock = { now },
            delayMs = { delays += it },
            ioDispatcher = Dispatchers.Default,
            listConcurrency = listConcurrency,
        )

    suspend fun run(forceAll: Boolean = false, checkTriggerConditions: Boolean = true): EngineOutcome =
        BackupRunner(deps).run(profile, connection, "手动", forceAll, checkTriggerConditions) { progress += it }

    fun hasLog(fragment: String): Boolean = logs.any { it.contains(fragment) }

    companion object {
        fun defaultProfile(): BackupProfile = BackupProfile(
            id = "p1",
            name = "相机",
            sourceKind = SourceKind.ALBUM,
            albumId = 1L,
            albumName = "Camera",
            remoteDir = "Backup/Camera",
            includeVideos = false,
            wifiOnly = false,
            maxPerRun = 300,
            retryCount = 2,
            layout = Layout.FLAT,
            conflict = ConflictPolicy.SKIP,
            dedup = false,
            parallelUpload = true,
        )
    }
}

fun ef(
    name: String,
    size: Long = 100L,
    lastModified: Long = 1_700_000_000_000L,
    uri: String? = null,
): EngineFile = EngineFile(
    uri = uri ?: "content://media/external/images/media/$name",
    displayName = name,
    size = size,
    lastModified = lastModified,
)
