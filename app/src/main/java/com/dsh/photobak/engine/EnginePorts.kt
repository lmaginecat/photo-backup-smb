package com.dsh.photobak.engine

import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.FileLog
import com.dsh.photobak.data.Layout
import com.dsh.photobak.smb.RemoteScan
import com.dsh.photobak.smb.SmbEntry
import com.dsh.photobak.smb.UploadResult
import com.dsh.photobak.util.DedupLedger
import com.dsh.photobak.util.DedupPending
import com.dsh.photobak.util.DirListing
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay

/**
 * 引擎对 SMB 的最小依赖面：一次执行对应一个会话实例。
 * 生产实现包装 [com.dsh.photobak.smb.SmbClient]，测试实现是内存假远端。
 */
interface EngineSmb {
    fun resolveShare(): String
    fun exists(share: String, path: String): Boolean
    fun listFileNames(share: String, dir: String): DirListing
    fun scanFiles(share: String, root: String): RemoteScan
    fun availableBytes(share: String): Long?
    fun cleanupStaleParts(share: String, dir: String, maxAgeMs: Long, now: Long): Int
    fun moveFile(share: String, from: String, to: String)
    fun deleteFile(share: String, path: String)
    fun dirExists(share: String, path: String): Boolean
    fun listDirs(share: String, path: String): List<SmbEntry>
    fun deleteTree(share: String, path: String)

    fun upload(
        file: EngineFile,
        share: String,
        remoteBase: String,
        layout: Layout,
        policy: ConflictPolicy,
        onBytes: ((Long) -> Unit)?,
        checkpoint: (() -> Unit)?,
    ): UploadResult
}

/** 增量索引（生产实现为 [com.dsh.photobak.data.BackupIndex]）。 */
interface EngineIndex {
    fun contains(key: String): Boolean
    fun add(key: String, sha256: String? = null)
    fun remove(key: String)
    fun flush()
}

/** 去重台账（生产实现为 [com.dsh.photobak.data.DedupStore]）。 */
interface EngineLedger {
    fun list(): List<DedupLedger.Entry>
    fun recordDeletes(deletes: List<DedupLedger.Delete>)
    fun remove(deletedPaths: Collection<String>)
}

interface EngineHistory {
    fun add(record: BackupRecord)
    fun update(record: BackupRecord)
}

interface EngineFileLogs {
    fun appendAll(logs: List<FileLog>)
}

interface EngineDedupPending {
    fun consumeApproval(profileId: String, count: Int, now: Long): Boolean
    fun save(pending: DedupPending)
}

/**
 * 暂停/停止控制端口。
 *
 * 暂停检查点改为挂起等待（v2 [com.dsh.photobak.core.state.PauseController] 语义）；
 * v1 兼容适配层仍桥接阻塞闸门，行为不变。
 */
interface RunControl {
    /** 运行中立即返回 true；暂停时挂起直到继续（true）或中止（false）。 */
    suspend fun awaitResume(): Boolean
    fun stopMessage(): String
    fun finish()
    val stopLatched: Boolean
}

/** 实时状态端口（生产实现转接 v1 `RunStatus`，P4 换成 `RunStateStore`）。 */
interface RunTracker {
    fun start(profileId: String, profileName: String)
    fun phase(phase: RunState.Phase)
    fun beginFile(index: Int, total: Int, name: String, size: Long)
    fun bytes(done: Long)
    fun parallel(index: Int, total: Int, name: String, bytesDone: Long, bytesTotal: Long, reset: Boolean)
    fun finish()
}

/**
 * 引擎全部外部依赖的显式集合：无全局单例、无 Android 类型，单测可逐项替换。
 * 只有 [EngineDeps] 一处装配点意味着"引擎碰了什么"可以一眼审完。
 */
class EngineDeps(
    val smbFactory: () -> EngineSmb,
    val indexFactory: (BackupProfile) -> EngineIndex,
    val ledger: EngineLedger,
    val history: EngineHistory,
    val fileLogs: EngineFileLogs,
    val dedupPending: EngineDedupPending,
    val scan: (BackupProfile) -> List<EngineFile>,
    val albumExists: (BackupProfile) -> Boolean,
    val checkConditions: (BackupProfile) -> String?,
    val findProfile: (String) -> BackupProfile?,
    val saveShare: (String) -> Unit,
    val tracker: RunTracker,
    val control: RunControl,
    val log: (String) -> Unit,
    val onFinished: () -> Unit = {},
    val clock: () -> Long = { System.currentTimeMillis() },
    val delayMs: suspend (Long) -> Unit = { delay(it) },
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** 远端校验并行列目录的路数（目录间彼此独立，IO 密集）。 */
    val listConcurrency: Int = 4,
)
