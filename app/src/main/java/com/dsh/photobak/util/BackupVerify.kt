package com.dsh.photobak.util

import com.dsh.photobak.domain.path.RemoteNameIndex
import com.dsh.photobak.domain.path.RemotePath

/**
 * 「校验备份」的纯逻辑：快速（名称+大小）与完整（读回比对 SHA-256）。
 *
 * 原则是「只补不删」：校验只生成报告，发现缺失/不符时把对应条目从增量索引里移除，
 * 让下次备份重新上传，绝不删除远端任何文件。
 */
object BackupVerify {

    enum class Mode(val label: String) {
        FAST("快速校验"),
        FULL("完整校验"),
    }

    /** 索引里一条已备份记录（由本地扫描结果 + 索引内容拼出）。 */
    data class Target(
        val key: String,
        val remoteName: String,
        val size: Long,
        val lastModified: Long,
        /** 上传时记录的 SHA-256；旧索引没有时为空。 */
        val hash: String?,
    )

    enum class ProblemKind(val label: String) {
        MISSING("远端缺失"),
        SIZE_MISMATCH("大小不符"),
        HASH_MISMATCH("内容不符"),
        NO_HASH("缺哈希"),
        UNVERIFIED("无法读取"),
    }

    data class Problem(
        val key: String,
        val remotePath: String,
        val kind: ProblemKind,
        val detail: String,
    )

    data class Report(
        val mode: Mode,
        val total: Int,
        val ok: Int,
        val problems: List<Problem>,
        /** 本地扫描到但索引里没有的项数（正常待备份，不算错误）。 */
        val pendingLocal: Int = 0,
    ) {
        fun count(kind: ProblemKind): Int = problems.count { it.kind == kind }

        /** 需要重新上传（可从索引移除）的项；缺哈希/无法读取不算。 */
        val needsReupload: List<Problem>
            get() = problems.filter {
                it.kind == ProblemKind.MISSING ||
                    it.kind == ProblemKind.SIZE_MISMATCH ||
                    it.kind == ProblemKind.HASH_MISMATCH
            }

        fun summary(): String = buildString {
            append("${mode.label}：共 $total 项，通过 $ok 项")
            val missing = count(ProblemKind.MISSING)
            val size = count(ProblemKind.SIZE_MISMATCH)
            val hash = count(ProblemKind.HASH_MISMATCH)
            val noHash = count(ProblemKind.NO_HASH)
            val unverified = count(ProblemKind.UNVERIFIED)
            if (missing > 0) append("，远端缺失 $missing")
            if (size > 0) append("，大小不符 $size")
            if (hash > 0) append("，内容不符 $hash")
            if (noHash > 0) append("，缺哈希 $noHash")
            if (unverified > 0) append("，无法读取 $unverified")
            if (pendingLocal > 0) append("，本地未备份 $pendingLocal")
        }

        fun detailText(limit: Int = 100): String {
            if (problems.isEmpty()) return "未发现异常。"
            return problems.take(limit).joinToString("\n") {
                "· [${it.kind.label}] ${it.remotePath}${if (it.detail.isBlank()) "" else " — ${it.detail}"}"
            } + if (problems.size > limit) "\n… 其余 ${problems.size - limit} 项已省略（详见日志）" else ""
        }
    }

    /** 目录列表（名称小写 -> 字节数）。 */
    sealed interface DirSizes {
        data class Found(val sizes: Map<String, Long>) : DirSizes
        data object Missing : DirSizes
        data object Unknown : DirSizes
    }

    /** 单个远端文件的读回结果。 */
    sealed interface ReadBack {
        data class Ok(val size: Long, val sha256: String) : ReadBack
        data object Missing : ReadBack
        data class Failed(val reason: String) : ReadBack
    }

    fun pathFor(base: String, layout: com.dsh.photobak.data.Layout, target: Target): String =
        RemotePath.join(base.trim().trim('/'), RemotePath.subDir(layout, target.lastModified), target.remoteName)

    /** 快速校验：按目录批量列出名称+大小，只发 1~2 次 SMB 往返。 */
    fun fast(
        targets: List<Target>,
        base: String,
        layout: com.dsh.photobak.data.Layout,
        listDir: (String) -> DirSizes,
        onProgress: ((Int, Int) -> Unit)? = null,
    ): Report {
        if (targets.isEmpty()) return Report(Mode.FAST, 0, 0, emptyList())
        val cleanBase = base.trim().trim('/')
        val byDir = targets.groupBy {
            RemotePath.join(cleanBase, RemotePath.subDir(layout, it.lastModified))
        }
        var ok = 0
        var done = 0
        val problems = ArrayList<Problem>()
        for ((dir, items) in byDir) {
            when (val listing = listDir(dir)) {
                is DirSizes.Found -> {
                    val lower = HashMap<String, Long>(listing.sizes.size * 2)
                    for ((name, size) in listing.sizes) lower[name.lowercase(java.util.Locale.US)] = size
                    // 目录级索引只建一次，替代逐目标编译正则 + 扫描整个目录
                    val index = RemoteNameIndex(lower.keys)
                    for (t in items) {
                        done++
                        val matches = matches(index, lower, t.remoteName)
                        val path = RemotePath.join(dir, t.remoteName)
                        when {
                            matches.isEmpty() -> problems += Problem(t.key, path, ProblemKind.MISSING, "远端未找到")
                            // 本地大小未知（<=0）时只确认存在
                            t.size <= 0L || matches.any { it.second == t.size } -> ok++
                            else -> problems += Problem(
                                t.key, path, ProblemKind.SIZE_MISMATCH,
                                "远端 ${matches.first().second} B / 本地 ${t.size} B"
                            )
                        }
                    }
                }

                DirSizes.Missing -> for (t in items) {
                    done++
                    problems += Problem(
                        t.key, RemotePath.join(dir, t.remoteName), ProblemKind.MISSING, "目录不存在"
                    )
                }

                DirSizes.Unknown -> for (t in items) {
                    done++
                    problems += Problem(
                        t.key, RemotePath.join(dir, t.remoteName), ProblemKind.UNVERIFIED, "目录无法读取"
                    )
                }
            }
            onProgress?.invoke(done, targets.size)
        }
        return Report(Mode.FAST, targets.size, ok, problems)
    }

    /**
     * 完整校验：逐个读回远端内容比对 SHA-256。
     * 索引里没有哈希的条目记 NO_HASH（不判断对错，也不自动补传）。
     */
    fun full(
        targets: List<Target>,
        base: String,
        layout: com.dsh.photobak.data.Layout,
        read: (String) -> ReadBack,
        onProgress: ((Int, Int) -> Unit)? = null,
    ): Report {
        if (targets.isEmpty()) return Report(Mode.FULL, 0, 0, emptyList())
        var ok = 0
        val problems = ArrayList<Problem>()
        var done = 0
        for (t in targets) {
            val path = pathFor(base, layout, t)
            when (val result = read(path)) {
                is ReadBack.Missing ->
                    problems += Problem(t.key, path, ProblemKind.MISSING, "远端未找到")

                is ReadBack.Failed ->
                    problems += Problem(t.key, path, ProblemKind.UNVERIFIED, result.reason)

                is ReadBack.Ok -> when {
                    t.size > 0L && result.size != t.size ->
                        problems += Problem(
                            t.key, path, ProblemKind.SIZE_MISMATCH,
                            "远端 ${result.size} B / 本地 ${t.size} B"
                        )

                    t.hash.isNullOrBlank() ->
                        problems += Problem(t.key, path, ProblemKind.NO_HASH, "旧索引无哈希，需全量重传后补齐")

                    result.sha256.equals(t.hash, ignoreCase = true) -> ok++

                    else -> problems += Problem(
                        t.key, path, ProblemKind.HASH_MISMATCH,
                        "远端 ${result.sha256.take(12)}… / 本地 ${t.hash.take(12)}…"
                    )
                }
            }
            done++
            onProgress?.invoke(done, targets.size)
        }
        return Report(Mode.FULL, targets.size, ok, problems)
    }

    /** 与远端校验一致：原名或重命名策略生成的 `名称 (n).扩展名` 都算命中。 */
    private fun matches(
        index: RemoteNameIndex,
        sizes: Map<String, Long>,
        original: String,
    ): List<Pair<String, Long>> {
        val found = ArrayList<Pair<String, Long>>(2)
        index.exactMatch(original)?.let { name ->
            found += name to (sizes[name] ?: -1L)
        }
        for (name in index.renamedMatches(original)) {
            found += name to (sizes[name] ?: -1L)
        }
        return found
    }
}
