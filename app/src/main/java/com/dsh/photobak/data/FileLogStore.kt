package com.dsh.photobak.data

import android.content.Context
import com.dsh.photobak.util.FileLogRetention
import com.dsh.photobak.util.LogBus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * 逐文件上传明细（file-log.json）。
 *
 * 按批次原子保留：只留下 batchId 仍在有效备份记录里的明细，孤儿明细自动清理。
 * 批次内明细完整保留，不再按条目数腰斩；上限来自备份记录的 120 天窗口。
 */
class FileLogStore(context: Context) {

    private val appContext = context.applicationContext
    private val file = File(appContext.filesDir, "file-log.json")

    @Synchronized
    fun appendAll(logs: List<FileLog>) {
        if (logs.isEmpty()) return
        // 明细损坏不能按"空旧数据"静默续写：保留副本后从本批重建
        val existing = try {
            readAll()
        } catch (e: CorruptDataException) {
            LogBus.log("逐文件明细损坏，已保留 ${file.name}.corrupt 并从本批重建")
            mutableListOf()
        }
        val all = existing.toMutableList()
        all.addAll(logs)
        // 历史读不到时不能拿空集合去裁明细（会把过往批次全当孤儿删掉），本轮跳过裁剪
        val historyIds = runCatching { HistoryStore(appContext).list().map { it.id }.toSet() }.getOrNull()
        if (historyIds == null) {
            LogBus.log("历史记录不可读，本轮跳过逐文件明细裁剪")
            writeAll(all)
            return
        }
        // 并入当前批次：防止历史落盘失败时把刚写入的明细当成孤儿裁掉
        val validBatchIds = historyIds + logs.map { it.batchId }.toSet()
        writeAll(FileLogRetention.retain(all, validBatchIds))
    }

    @Synchronized
    fun forBatch(batchId: String): List<FileLog> {
        if (batchId.isBlank()) return emptyList()
        return readAll()
            .filter { it.batchId == batchId }
            .sortedBy { it.at }
    }

    @Synchronized
    fun countForBatch(batchId: String): Int =
        readAll().count { it.batchId == batchId }

    @Synchronized
    fun clear() {
        if (file.exists() && !file.delete()) throw IOException("无法删除逐文件明细文件")
    }

    /** 文件损坏时抛 [CorruptDataException]；调用方不得按"没有明细"处理。 */
    private fun readAll(): MutableList<FileLog> =
        AtomicFiles.readJson(file) { text ->
            val root = JSONObject(text)
            val array = root.optJSONArray("entries") ?: JSONArray()
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { FileLog.fromJson(it) }
            }.toMutableList()
        } ?: mutableListOf()

    /** 写盘失败抛 IOException，由调用方记录/提示。 */
    private fun writeAll(entries: List<FileLog>) {
        val array = JSONArray()
        entries.sortedByDescending { it.at }.forEach { array.put(it.toJson()) }
        AtomicFiles.writeText(file, JSONObject().put("version", 1).put("entries", array).toString())
    }

}
