package com.dsh.photobak.util

import com.dsh.photobak.data.Layout
import com.dsh.photobak.domain.path.RemoteNameIndex
import com.dsh.photobak.domain.path.RemotePath

/**
 * 远端目录的列出结果。
 *
 * 必须区分「目录不存在」和「读不出来」：前者说明文件真的没了、应当补传；
 * 后者只是这一轮网络/权限有问题，按"没删"处理才安全——否则一次抖动就会让
 * RENAME 策略把同一批照片再传一遍，远端堆出 `xxx (1).jpg`、`xxx (2).jpg`。
 */
sealed interface DirListing {
    data class Found(val names: Set<String>) : DirListing
    data object Missing : DirListing
    data object Unknown : DirListing
}

/**
 * 增量索引的远端校验。
 *
 * 索引（[com.dsh.photobak.data.BackupIndex]）记的是「我传过这个文件」，
 * 但远端是用户可以直接操作的目录：清空、删子目录、重建共享都会让索引说谎。
 * 这种情况下旧逻辑会一直返回「无新文件，已是最新状态」，用户看到的就是
 * 「目标目录明明空的，却怎么都不备份」。
 *
 * 只接收三元组（索引键、远端文件名、修改时间），不碰 `Uri`/`Context`，
 * 这样这套"到哪儿找文件、缺没缺"的判断可以直接用 JVM 单测覆盖。
 *
 * 校验按需查询、按目录批量：同一目录只列一次，用文件名集合判断在不在，
 * 而不是对每个文件各发一次 stat。索引里的文件通常只落在 1~2 个目录里，
 * 一轮校验就是 2~3 次 SMB 往返。
 */
object RemoteVerifier {

    /** 一条"索引说已备份"的记录，字段刚好够算出远端路径。 */
    data class Entry(
        val key: String,
        /** 上传时使用的远端文件名（已过 [RemotePath.sanitize]）。 */
        val remoteName: String,
        val lastModified: Long,
    )

    data class Result(
        /** 索引里记为已备份、但远端已不存在的文件键（需要重新上传）。 */
        val missingKeys: List<String>,
        /** 成功列出的目录数。 */
        val checkedDirs: Int,
        /** 列不出来、只能沿用旧判断的目录数。 */
        val unverifiedDirs: Int,
        /** 目标目录整体不存在或为空——通常是远端被清空/重建。 */
        val remoteMissing: Boolean,
    ) {
        val missingCount: Int get() = missingKeys.size
    }

    /**
     * @param list 列出「相对任务目标目录的某个子目录」下的文件名；目录不存在返回
     *   [DirListing.Missing]，读取失败返回 [DirListing.Unknown]
     */
    fun verify(
        entries: List<Entry>,
        remoteBase: String,
        layout: Layout,
        list: (String) -> DirListing,
    ): Result = verifyAll(entries, remoteBase, layout) { dirs -> dirs.associateWith(list) }

    /**
     * 与 [verify] 相同，但所有要核对的目录一次性交给 [listAll]（实现方可并行预取）。
     * 分层布局一年下来有几十个目录，串行逐个列目录就是几十个 SMB 往返；
     * [listAll] 返回里缺少的目录按 [DirListing.Unknown] 处理（宁可不判缺失）。
     */
    fun verifyAll(
        entries: List<Entry>,
        remoteBase: String,
        layout: Layout,
        listAll: (Set<String>) -> Map<String, DirListing>,
    ): Result {
        if (entries.isEmpty()) return Result(emptyList(), 0, 0, false)
        val base = remoteBase.trim().trim('/')
        val byDir = groupByDir(entries, base, layout)
        return compute(base, byDir, listAll(byDir.keys))
    }

    /**
     * 与 [verifyAll] 语义相同，但允许 [listAll] 挂起（v2 引擎用协程并行列目录）。
     * 收不同名方法避免 JVM 签名擦除冲突。
     */
    suspend fun verifyAllSuspend(
        entries: List<Entry>,
        remoteBase: String,
        layout: Layout,
        listAll: suspend (Set<String>) -> Map<String, DirListing>,
    ): Result {
        if (entries.isEmpty()) return Result(emptyList(), 0, 0, false)
        val base = remoteBase.trim().trim('/')
        val byDir = groupByDir(entries, base, layout)
        return compute(base, byDir, listAll(byDir.keys))
    }

    private fun groupByDir(entries: List<Entry>, base: String, layout: Layout): Map<String, List<Entry>> =
        entries.groupBy { RemotePath.join(base, RemotePath.subDir(layout, it.lastModified)) }

    private fun compute(
        base: String,
        byDir: Map<String, List<Entry>>,
        listings: Map<String, DirListing>,
    ): Result {
        val missing = ArrayList<String>()
        var checked = 0
        var unknown = 0
        var baseMissing = false

        for ((dir, items) in byDir) {
            when (val listing = listings[dir] ?: DirListing.Unknown) {
                is DirListing.Found -> {
                    checked++
                    // 每个目录只建一次索引：原名直查 + 重命名副本分桶，
                    // 不再对每个目标文件编译正则并全目录扫描
                    val index = RemoteNameIndex(listing.names)
                    if (dir == base && listing.names.isEmpty()) baseMissing = true
                    for (item in items) {
                        if (!present(index, item.remoteName)) missing += item.key
                    }
                }

                DirListing.Missing -> {
                    checked++
                    items.mapTo(missing) { it.key }
                    // 平铺任务的文件就在目标目录本身；分层任务命中的是子目录
                    if (dir == base) baseMissing = true
                }

                DirListing.Unknown -> unknown++
            }
        }
        return Result(missing, checked, unknown, baseMissing)
    }

    /**
     * 远端是否已有这份文件：原名命中，或命中重命名策略产生的 `名称 (n).扩展名`。
     * SMB 名称大小写不敏感，统一按小写比较。
     */
    private fun present(index: RemoteNameIndex, original: String): Boolean = index.contains(original)
}
