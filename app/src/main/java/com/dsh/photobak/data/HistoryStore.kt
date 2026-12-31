package com.dsh.photobak.data

import android.content.Context
import com.dsh.photobak.data.codec.HistoryCodec
import com.dsh.photobak.data.storage.JsonStore
import com.dsh.photobak.data.storage.StoreLocks
import com.dsh.photobak.util.HistoryRetention
import java.io.File
import java.io.IOException

/**
 * 备份历史记录（history.json），按开始时间倒序、只保留最近 [HistoryRetention.DAYS] 天（不设条数上限）。
 *
 * 进程内缓存：历史可能积累几百条（真机 394 条 / 178KB），首页渲染、备份结束、后台服务、
 * 文件明细等多个组件都会读它。每次都读盘 + JSON 解析会让主线程跳帧上百帧。
 *
 * v2.0（H-A）：缓存降为**实例字段**（不再有伴生静态可变状态），以文件签名
 * `(lastModified, length)` 失效；写盘后写穿本实例缓存。文件不存在时签名为 `(0, -1)`，
 * 不会与任何已写文件（长度 > 0）混淆。
 */
class HistoryStore internal constructor(
    private val file: File,
    locks: StoreLocks = StoreLocks.default,
) {

    constructor(context: Context) : this(File(context.applicationContext.filesDir, "history.json"))

    private val store = JsonStore(file, HistoryCodec, locks = locks)

    private var cachedAt: Long = -1L
    private var cachedLength: Long = -1L
    private var cached: List<BackupRecord>? = null

    @Synchronized
    fun list(): List<BackupRecord> = store.locked {
        readAll().sortedByDescending { it.startedAt }
    }

    @Synchronized
    fun latest(): BackupRecord? = list().firstOrNull()

    @Synchronized
    fun add(record: BackupRecord) {
        store.locked {
            val all = readAll().toMutableList()
            all.add(record)
            writeAll(all)
        }
    }

    /** 按 id 原地更新；找不到则追加。 */
    @Synchronized
    fun update(record: BackupRecord) {
        store.locked {
            val all = readAll().toMutableList()
            val index = all.indexOfFirst { it.id == record.id }
            if (index >= 0) all[index] = record else all.add(record)
            writeAll(all)
        }
    }

    @Synchronized
    fun clear() {
        store.locked {
            if (file.exists() && !file.delete()) throw IOException("无法删除历史记录文件")
            cachedAt = -1L
            cachedLength = -1L
            cached = null
        }
    }

    /** 文件损坏时抛 [CorruptDataException]，不再当作"空历史"返回并写回覆盖。 */
    private fun readAll(): MutableList<BackupRecord> {
        val exists = file.exists()
        val modified = if (exists) file.lastModified() else 0L
        val length = if (exists) file.length() else -1L
        val hit = cached
        if (hit != null && cachedAt == modified && cachedLength == length) return hit.toMutableList()

        // 读取时也按时间裁剪：即使 App 很久没写盘，界面也不会显示过期记录
        val parsed: List<BackupRecord> = store.read()
            ?.let { HistoryRetention.retain(it) }
            ?: emptyList()
        cached = parsed
        cachedAt = modified
        cachedLength = length
        return parsed.toMutableList()
    }

    /** 写盘失败抛 IOException，且不会改动已有文件与缓存。 */
    private fun writeAll(records: List<BackupRecord>) {
        val trimmed = HistoryRetention.retain(records)
            .sortedByDescending { it.startedAt }
        store.write(trimmed)
        // 写盘成功后同步刷新缓存（lastModified 可能有 1s 精度问题，不能只靠文件时间）
        cached = trimmed
        val exists = file.exists()
        cachedAt = if (exists) file.lastModified() else 0L
        cachedLength = if (exists) file.length() else -1L
    }
}
