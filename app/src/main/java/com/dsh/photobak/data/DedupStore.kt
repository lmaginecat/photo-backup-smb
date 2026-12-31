package com.dsh.photobak.data

import android.content.Context
import com.dsh.photobak.data.codec.DedupLedgerCodec
import com.dsh.photobak.data.storage.JsonStore
import com.dsh.photobak.data.storage.StoreLocks
import com.dsh.photobak.util.DedupLedger
import java.io.File

/**
 * 去重台账的持久化（dedup-ledger.json），规则见 [DedupLedger]。
 *
 * 这是**派生数据**，不是用户配置：损坏时保留一份 `.corrupt` 后按空台账继续
 * （最多导致一次补传，不会丢配置/历史），并照常接受后续写入。
 *
 * 多个任务串行共用一份文件，锁用进程级路径锁（[StoreLocks]，v2.0 起经 [JsonStore] 统一），
 * 避免不同实例的读改写互相覆盖。
 */
class DedupStore internal constructor(
    private val file: File,
    locks: StoreLocks = StoreLocks.default,
    private val log: (String) -> Unit = {},
) {

    constructor(context: Context, log: (String) -> Unit = {}) : this(
        File(context.applicationContext.filesDir, FILE_NAME),
        log = log,
    )

    private val store = JsonStore(file, DedupLedgerCodec, locks = locks)

    fun list(): List<DedupLedger.Entry> = store.locked { readOrReset() }

    /** 记录一次去重删除；写盘失败向上抛，由调用方决定是否只记日志。 */
    fun recordDelete(deletedPath: String, keeperPath: String, size: Long, at: Long = System.currentTimeMillis()) {
        recordDeletes(listOf(DedupLedger.Delete(deletedPath, keeperPath, size, at)))
    }

    /**
     * 批量记录一轮去重删除：只读一次、写一次。
     * 逐条调用时每删一个文件都要全量重写 + fsync，首次清理几百项时是 O(n²) 次同步写。
     * 写盘失败向上抛，由调用方决定是否只记日志。
     */
    fun recordDeletes(deletes: Collection<DedupLedger.Delete>) {
        if (deletes.isEmpty()) return
        store.locked {
            store.write(DedupLedger.recordAll(readOrReset(), deletes.toList()))
        }
    }

    /** 移除保留副本已不存在的条目；没有可移除项时不写盘。 */
    fun remove(deletedPaths: Collection<String>) {
        if (deletedPaths.isEmpty()) return
        store.locked {
            val current = readOrReset()
            val next = DedupLedger.without(current, deletedPaths)
            if (next.size != current.size) store.write(next)
        }
    }

    /** 损坏时 [JsonStore] 已保留 `.corrupt`；这里按空台账继续（最多一次补传）。 */
    private fun readOrReset(): List<DedupLedger.Entry> = try {
        store.read() ?: emptyList()
    } catch (e: CorruptDataException) {
        // 单测（纯 JVM）里没有 android.util.Log，日志失败不能影响台账读取
        runCatching {
            log("去重台账损坏，已保留 $FILE_NAME${AtomicFiles.CORRUPT_SUFFIX}，按空台账继续")
        }
        emptyList()
    }

    private companion object {
        const val FILE_NAME = "dedup-ledger.json"
    }
}
