package com.dsh.photobak.data

import android.content.Context
import com.dsh.photobak.util.DedupLedger
import com.dsh.photobak.util.LogBus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 去重台账的持久化（dedup-ledger.json），规则见 [DedupLedger]。
 *
 * 这是**派生数据**，不是用户配置：损坏时保留一份 `.corrupt` 后按空台账继续
 * （最多导致一次补传，不会丢配置/历史），并照常接受后续写入。
 *
 * 多个任务串行共用一份文件，锁用进程级（与 [ProfileStore] 相同），
 * 避免不同实例的读改写互相覆盖。
 */
class DedupStore internal constructor(private val file: File) {

    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, FILE_NAME)
    )

    fun list(): List<DedupLedger.Entry> = synchronized(LOCK) { read() }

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
        synchronized(LOCK) {
            write(DedupLedger.recordAll(read(), deletes.toList()))
        }
    }

    /** 移除保留副本已不存在的条目；没有可移除项时不写盘。 */
    fun remove(deletedPaths: Collection<String>) {
        if (deletedPaths.isEmpty()) return
        synchronized(LOCK) {
            val current = read()
            val next = DedupLedger.without(current, deletedPaths)
            if (next.size != current.size) write(next)
        }
    }

    private fun read(): List<DedupLedger.Entry> = try {
        AtomicFiles.readJson(file) { text ->
            val root = JSONObject(text)
            val array = root.optJSONArray("entries") ?: JSONArray()
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val deleted = item.optString("deletedPath").trim().trim('/')
                val keeper = item.optString("keeperPath").trim().trim('/')
                if (deleted.isBlank() || keeper.isBlank()) return@mapNotNull null
                DedupLedger.Entry(
                    deletedPath = deleted,
                    keeperPath = keeper,
                    size = item.optLong("size", 0L),
                    at = item.optLong("at", 0L),
                )
            }
        } ?: emptyList()
    } catch (e: CorruptDataException) {
        // 单测（纯 JVM）里没有 android.util.Log，日志失败不能影响台账读取
        runCatching {
            LogBus.log("去重台账损坏，已保留 $FILE_NAME${AtomicFiles.CORRUPT_SUFFIX}，按空台账继续")
        }
        emptyList()
    }

    private fun write(entries: List<DedupLedger.Entry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("deletedPath", entry.deletedPath)
                    .put("keeperPath", entry.keeperPath)
                    .put("size", entry.size)
                    .put("at", entry.at)
            )
        }
        AtomicFiles.writeText(
            file,
            JSONObject().put("version", 1).put("entries", array).toString()
        )
    }

    private companion object {
        const val FILE_NAME = "dedup-ledger.json"
        /** 所有实例共享，保证跨页面的读改写原子。 */
        val LOCK = Any()
    }
}
