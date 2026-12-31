package com.dsh.photobak.data

import android.content.Context
import com.dsh.photobak.data.codec.FileLogCodec
import com.dsh.photobak.data.storage.JsonStore
import com.dsh.photobak.data.storage.StoreLocks
import com.dsh.photobak.util.FileLogRetention
import java.io.File
import java.io.IOException

/**
 * 逐文件上传明细（file-log.json）。
 *
 * 按批次原子保留：只留下 batchId 仍在有效备份记录里的明细，孤儿明细自动清理。
 * 批次内明细完整保留，不再按条目数腰斩；上限来自备份记录的 120 天窗口。
 *
 * v2.0：读写/路径锁统一走 [JsonStore]；损坏策略（R-A）在仓库层——
 * 读路径抛 [CorruptDataException]，`appendAll` 捕获后保留副本并从本批重建。
 */
class FileLogStore internal constructor(
    private val file: File,
    private val historyIdsProvider: () -> Set<String>,
    locks: StoreLocks = StoreLocks.default,
    private val log: (String) -> Unit = {},
) {

    constructor(context: Context, log: (String) -> Unit = {}) : this(
        File(context.applicationContext.filesDir, "file-log.json"),
        historyIdsProvider = {
            HistoryStore(context.applicationContext).list().map { it.id }.toSet()
        },
        log = log,
    )

    private val store = JsonStore(file, FileLogCodec, locks = locks)

    fun appendAll(logs: List<FileLog>) {
        if (logs.isEmpty()) return
        store.locked {
            // 明细损坏不能按"空旧数据"静默续写：保留副本后从本批重建
            val existing = try {
                store.read() ?: emptyList()
            } catch (e: CorruptDataException) {
                runCatching { log("逐文件明细损坏，已保留 ${file.name}.corrupt 并从本批重建") }
                emptyList()
            }
            val all = existing.toMutableList()
            all.addAll(logs)
            // 历史读不到时不能拿空集合去裁明细（会把过往批次全当孤儿删掉），本轮跳过裁剪
            val historyIds = runCatching { historyIdsProvider() }.getOrNull()
            if (historyIds == null) {
                runCatching { log("历史记录不可读，本轮跳过逐文件明细裁剪") }
                writeAll(all)
                return@locked
            }
            // 并入当前批次：防止历史落盘失败时把刚写入的明细当成孤儿裁掉
            val validBatchIds = historyIds + logs.map { it.batchId }.toSet()
            writeAll(FileLogRetention.retain(all, validBatchIds))
        }
    }

    fun forBatch(batchId: String): List<FileLog> {
        if (batchId.isBlank()) return emptyList()
        return (store.read() ?: emptyList())
            .filter { it.batchId == batchId }
            .sortedBy { it.at }
    }

    fun countForBatch(batchId: String): Int =
        (store.read() ?: emptyList()).count { it.batchId == batchId }

    fun clear() {
        store.locked {
            if (file.exists() && !file.delete()) throw IOException("无法删除逐文件明细文件")
        }
    }

    /** 写盘失败抛 IOException，由调用方记录/提示；按时间倒序落盘。 */
    private fun writeAll(entries: List<FileLog>) {
        store.write(entries.sortedByDescending { it.at })
    }
}
