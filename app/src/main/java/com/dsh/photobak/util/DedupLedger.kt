package com.dsh.photobak.util

import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * 去重台账的纯计算部分（不碰文件与 SMB，便于单测）。
 *
 * 解决的问题：跨目录去重删掉某个副本后，该副本所属任务的增量索引仍记着
 * "这个文件我传过"。下一轮它的远端校验会发现文件不见了 → 重新上传 → 去重又
 * 认为新传的这份更新、删掉另一份 → 另一份的任务再补传……形成
 * 「A 传 → 删 B → B 补传 → 删 A」的来回搬运，大视频会被反复上传、远端副本反复删除。
 *
 * 台账记一条：**哪个远端路径被当作重复副本删掉了、当时保留的是哪一份、大小多少**。
 * 后续任何任务扫到源文件时，如果它按规则会落到这个被删路径（同名同大小），且保留
 * 副本仍在，就跳过重复上传；保留副本被用户删掉后，条目自动失效，恢复补传。
 *
 * 路径一律按相对共享根、小写归一（SMB 大小写不敏感），展示/写日志时保留原样。
 */
object DedupLedger {

    /** 条目上限：去重是辅助能力，台账不能无限增长；按时间淘汰最老的。 */
    const val MAX_ENTRIES = 5_000

    data class Entry(
        /** 被去重删除的远端路径（相对共享根），保留原始大小写用于展示。 */
        val deletedPath: String,
        /** 当时保留的副本路径（相对共享根）。 */
        val keeperPath: String,
        /** 同名同大小判定中的字节数。 */
        val size: Long,
        /** 记录时间（毫秒时间戳），用于容量淘汰。 */
        val at: Long,
    )

    /** 一条待写入台账的去重删除记录（由 dedupRemote 的删除回调累积）。 */
    data class Delete(
        val deletedPath: String,
        val keeperPath: String,
        val size: Long,
        val at: Long,
    )

    /** 核对某条台账「保留副本是否仍在」的结论。 */
    sealed interface Verdict {
        /** 保留副本确认仍在：对应的源文件本轮写入索引但跳过上传。 */
        data class KeepSkipped(val key: String) : Verdict

        /** 保留副本确认已不在：移除该台账条目，对应源文件恢复补传。 */
        data class Revoke(val deletedPath: String) : Verdict

        /** 无法确认（连接失败/探测异常）：本轮不能当成「无新文件」报成功。 */
        data class Unverified(val deletedPath: String, val reason: String) : Verdict
    }

    fun normalize(path: String): String =
        path.trim().replace('\\', '/').trim('/').lowercase(Locale.US)

    /**
     * 源文件按默认落点是否会撞上一条台账记录：被删路径相同且大小相同。
     * 大小不同说明源文件已变化（或被换了内容），不能当作同一份跳过。
     */
    fun match(entries: List<Entry>, destPath: String, size: Long): Entry? {
        if (size <= 0L) return null
        val key = normalize(destPath)
        if (key.isBlank()) return null
        return entries.firstOrNull { normalize(it.deletedPath) == key && it.size == size }
    }

    /**
     * 预先建好索引的台账匹配器：与 [match] 语义相同（同一被删路径取第一条），
     * 但把「每个源文件线性扫一遍台账」的 O(文件数 × 台账条数) 降为 O(1) 查询。
     * 台账上限 5000 条、源文件上万时，旧写法是一轮几千万次字符串归一化。
     */
    class Matcher private constructor(private val byKey: HashMap<String, Entry>) {
        fun match(destPath: String, size: Long): Entry? {
            if (size <= 0L) return null
            val key = normalize(destPath)
            if (key.isBlank()) return null
            return byKey[key + "|" + size]
        }

        companion object {
            fun of(entries: List<Entry>): Matcher {
                val map = HashMap<String, Entry>(entries.size * 2)
                for (e in entries) {
                    val key = normalize(e.deletedPath) + "|" + e.size
                    // 与 firstOrNull 一致：同键保留先出现的那条
                    map.putIfAbsent(key, e)
                }
                return Matcher(map)
            }
        }
    }

    /**
     * 记录一次去重删除（[deletedPath] 被删、[keeperPath] 保留）。
     *
     * - 同一被删路径的旧记录被本次替换；
     * - 若 [keeperPath] 自己曾是被删副本（重新上传后反超成为保留项），删除旧记录，
     *   不能留下"自己保留自己"的无效条目；
     * - 若某个旧记录原本以 [deletedPath] 作为保留副本（多条副本链），改指向新的保留副本，
     *   避免旧记录指向一个已经不存在的文件而永久失效；
     * - 超过 [limit] 时按时间淘汰最老条目。
     */
    fun record(
        entries: List<Entry>,
        deletedPath: String,
        keeperPath: String,
        size: Long,
        at: Long,
        limit: Int = MAX_ENTRIES,
    ): List<Entry> {
        val deleted = deletedPath.trim().trim('/')
        val keeper = keeperPath.trim().trim('/')
        val deletedKey = normalize(deleted)
        val keeperKey = normalize(keeper)
        if (deletedKey.isBlank() || keeperKey.isBlank() || deletedKey == keeperKey) return entries

        val next = ArrayList<Entry>(entries.size + 1)
        for (entry in entries) {
            val entryDeleted = normalize(entry.deletedPath)
            val entryKeeper = normalize(entry.keeperPath)
            when {
                entryDeleted == deletedKey -> Unit
                entryDeleted == keeperKey -> Unit
                entryKeeper == deletedKey -> next += entry.copy(keeperPath = keeper)
                else -> next += entry
            }
        }
        next += Entry(deletedPath = deleted, keeperPath = keeper, size = size, at = at)
        return next
            .sortedWith(compareByDescending<Entry> { it.at }.thenBy { normalize(it.deletedPath) })
            .take(limit.coerceAtLeast(1))
    }

    /**
     * 批量应用多条 [record]：调用方在内存里累积一次去重删除的全部条目，
     * 结束（或异常退出）后一次性落盘，避免每删一个文件就重读+全量重写+fsync。
     */
    fun recordAll(
        entries: List<Entry>,
        deletes: List<Delete>,
        limit: Int = MAX_ENTRIES,
    ): List<Entry> {
        if (deletes.isEmpty()) return entries
        var current = entries
        for (delete in deletes) {
            current = record(current, delete.deletedPath, delete.keeperPath, delete.size, delete.at, limit)
        }
        return current
    }

    /**
     * 按探测结果给候选（源文件 indexKey + 命中的台账条目）分类。
     *
     * [probe] 返回 true 表示保留副本存在、false 表示已不存在；抛异常表示无法确认。
     * 一旦某条探测失败，后续条目不再继续探测（服务器不可达时避免每条都等超时），
     * 统一标为 [Verdict.Unverified]——调用方不能把这一轮当成功处理。
     */
    fun inspect(candidates: List<Pair<String, Entry>>, probe: (Entry) -> Boolean): List<Verdict> {
        val out = ArrayList<Verdict>(candidates.size)
        var failure: String? = null
        for ((key, entry) in candidates) {
            val reason = failure
            if (reason != null) {
                out += Verdict.Unverified(entry.deletedPath, reason)
                continue
            }
            try {
                out += if (probe(entry)) {
                    Verdict.KeepSkipped(key)
                } else {
                    Verdict.Revoke(entry.deletedPath)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Exception) {
                val text = "${t.javaClass.simpleName} ${t.message ?: ""}".trim()
                failure = text
                out += Verdict.Unverified(entry.deletedPath, text)
            }
        }
        return out
    }

    /** 删除指定被删路径的台账记录（保留副本已确认不存在时调用，让补传恢复正常）。 */
    fun without(entries: List<Entry>, deletedPaths: Collection<String>): List<Entry> {
        if (deletedPaths.isEmpty()) return entries
        val keys = deletedPaths.map(::normalize).toSet()
        return entries.filterNot { normalize(it.deletedPath) in keys }
    }
}
