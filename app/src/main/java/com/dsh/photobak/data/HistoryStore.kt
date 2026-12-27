package com.dsh.photobak.data

import android.content.Context
import com.dsh.photobak.util.HistoryRetention
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * 备份历史记录（history.json），按开始时间倒序、只保留最近 [HistoryRetention.DAYS] 天（不设条数上限）。
 *
 * 进程内缓存：历史可能积累几百条（真机 394 条 / 178KB），首页渲染、备份结束、后台服务、
 * 文件明细等多个组件都会读它。每次都读盘 + JSON 解析会让主线程跳帧上百帧。
 * 这里缓存解析结果，用文件最后修改时间做失效信号——外部改文件（adb/调试）也能感知。
 */
class HistoryStore(context: Context) {

    private val file = File(context.applicationContext.filesDir, "history.json")

    @Synchronized
    fun list(): List<BackupRecord> = readAll().sortedByDescending { it.startedAt }

    @Synchronized
    fun latest(): BackupRecord? = list().firstOrNull()

    @Synchronized
    fun add(record: BackupRecord) {
        val all = readAll().toMutableList()
        all.add(record)
        writeAll(all)
    }

    /** 按 id 原地更新；找不到则追加。 */
    @Synchronized
    fun update(record: BackupRecord) {
        val all = readAll().toMutableList()
        val index = all.indexOfFirst { it.id == record.id }
        if (index >= 0) all[index] = record else all.add(record)
        writeAll(all)
    }

    @Synchronized
    fun clear() {
        if (file.exists() && !file.delete()) throw IOException("无法删除历史记录文件")
        cachedAt = -1L
        cached = emptyList()
    }

    /** 文件损坏时抛 [CorruptDataException]，不再当作"空历史"返回并写回覆盖。 */
    private fun readAll(): MutableList<BackupRecord> {
        val modified = if (file.exists()) file.lastModified() else 0L
        if (cachedAt == modified && cached != null) return cached!!.toMutableList()

        val parsed = AtomicFiles.readJson(file) { text ->
            val root = JSONObject(text)
            val array = root.optJSONArray("records") ?: JSONArray()
            val items = (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { BackupRecord.fromJson(it) }
            }
            // 读取时也按时间裁剪：即使 App 很久没写盘，界面也不会显示过期记录
            HistoryRetention.retain(items).toMutableList()
        } ?: mutableListOf()
        cached = parsed.toList()
        cachedAt = modified
        return parsed
    }

    /** 写盘失败抛 IOException，且不会改动已有文件与缓存。 */
    private fun writeAll(records: List<BackupRecord>) {
        val trimmed = HistoryRetention.retain(records)
            .sortedByDescending { it.startedAt }
        val array = JSONArray()
        trimmed.forEach { array.put(it.toJson()) }
        AtomicFiles.writeText(file, JSONObject().put("version", 1).put("records", array).toString())
        // 写盘成功后同步刷新缓存（lastModified 可能有 1s 精度问题，不能只靠文件时间）
        cached = trimmed
        cachedAt = if (file.exists()) file.lastModified() else 0L
    }

    private companion object {
        /** -1 表示无缓存（文件不存在时 lastModified=0，用 -1 区分）。 */
        var cachedAt: Long = -1L
        var cached: List<BackupRecord>? = null
    }
}
