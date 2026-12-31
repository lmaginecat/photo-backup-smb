package com.dsh.photobak.domain.dedup

import java.util.Locale

/**
 * 跨目录去重的判定规则（纯计算，不碰 SMB）。
 *
 * 背景：同一个相册可能被两份任务覆盖（例如「相机」和「截图」两个相册里都有
 * 同一张图），或者用户换过目标目录再传一遍，远端就会出现同名同大小的多份副本。
 * 这里把「哪些该删、删哪份、留哪份」抽成纯函数，方便单测覆盖那些容易写反的
 * 比较方向——真删错了是不可逆的。
 *
 * 三条硬约束：
 * 1. **只认同名且同大小**。读哈希需要把远端文件下载回手机，531 MB 的视频会让
 *    每轮备份慢到不可用；元数据比对足够覆盖重复上传这个场景。
 * 2. **只在不同目录之间去重**。同一目录里出现同名同大小本身就不正常（SMB
 *    大小写不敏感），此时不做任何删除，避免误伤。
 * 3. **非媒体文件、0 字节文件一律不参与**。目录范围是「目标目录的上一级」，
 *    里面可能混着 `.nomedia`、`Thumbs.db` 这类恰好同名的空文件。
 */
object RemoteDedup {

    /** 参与去重的媒体扩展名。刻意收敛在这个范围：备份目录里可能混着配置文件。 */
    private val MEDIA_EXT = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif",
        "dng", "raw", "arw", "cr2", "nef", "orf", "rw2", "tif", "tiff",
        "mp4", "mov", "m4v", "3gp", "3gpp", "mkv", "avi", "webm",
        "ts", "mts", "m2ts", "wmv", "flv",
    )

    /** 单轮最多删多少份。首次开启时重复可能很多，分批清理比一次删几百份更稳。 */
    const val DEFAULT_LIMIT = 500

    /** 一条远端文件。path 是相对共享根的完整路径。 */
    data class Entry(
        val path: String,
        val size: Long,
        /** 远端创建时间（Samba 不提供时为 0），代表「什么时候被放进这个目录」。 */
        val createdAt: Long = 0L,
        /** 远端修改时间——本 App 上传时会回写成拍摄时间，所以不能单独用来判断新旧。 */
        val modifiedAt: Long = 0L,
    ) {
        val dir: String get() = path.substringBeforeLast('/', "")
        val name: String get() = path.substringAfterLast('/')

        /** 添加时间：优先创建时间，拿不到时退回修改时间。 */
        val addedAt: Long get() = if (createdAt > 0L) createdAt else modifiedAt

        /** 去重键：文件名（大小写不敏感）+ 字节数。 */
        val identity: String get() = name.lowercase(Locale.US) + "|" + size
    }

    /** 一份待删除的重复文件，附带保留项，便于写进日志与明细。 */
    data class Delete(
        val path: String,
        val name: String,
        val size: Long,
        val addedAt: Long,
        val keeperPath: String,
        val keeperAddedAt: Long,
    )

    /**
     * @param groups 命中的重复组数（有 2 份及以上同名的媒体文件）
     * @param files 参与判定的文件数（已过滤非媒体/0 字节）
     * @param truncated 是否因为上限被截断，剩余部分留给下一轮
     */
    data class Plan(
        val deletes: List<Delete>,
        val groups: Int,
        val files: Int,
        val truncated: Boolean,
    ) {
        val count: Int get() = deletes.size
    }

    /**
     * 算出删除计划。
     *
     * @param files 扫描到的全部远端文件
     * @param preferDir 本任务的目标目录：时间戳打平时优先保留这里的副本，
     *   否则会出现「刚传上去就被判为较旧删掉、下一轮再传」的来回搬运
     * @param limit 本轮删除上限
     */
    fun plan(
        files: List<Entry>,
        preferDir: String,
        limit: Int = DEFAULT_LIMIT,
    ): Plan {
        val candidates = files.filter { it.size > 0L && isMedia(it.name) }
        val preferred = preferDir.trim().trim('/')

        val losers = ArrayList<Delete>()
        var groups = 0

        candidates.groupBy { it.identity }.forEach { (_, same) ->
            // 同目录内的同名同大小不做处理：正常文件系统上这不该出现，
            // 出现了说明是大小写等边缘情况，宁可不动。
            if (same.size < 2) return@forEach
            if (same.map { it.dir.lowercase(Locale.US) }.distinct().size < 2) return@forEach

            groups++
            val sorted = same.sortedWith(keepFirst(preferred))
            val keeper = sorted.first()
            sorted.drop(1).forEach { loser ->
                losers += Delete(
                    path = loser.path,
                    name = loser.name,
                    size = loser.size,
                    addedAt = loser.addedAt,
                    keeperPath = keeper.path,
                    keeperAddedAt = keeper.addedAt,
                )
            }
        }

        var result = losers.sortedBy { it.path.lowercase(Locale.US) }
        val truncated = result.size > limit
        if (truncated) result = result.take(limit.coerceAtLeast(0))
        return Plan(result, groups, candidates.size, truncated)
    }

    /**
     * 保留顺序：添加时间新的排前面；打平时优先本任务目录，再优先层级浅的，
     * 最后按路径字典序保证结果稳定（同一批文件每次算出来的计划必须一致）。
     */
    private fun keepFirst(preferDir: String): Comparator<Entry> =
        compareByDescending<Entry> { it.addedAt }
            .thenByDescending { if (under(it.dir, preferDir)) 1 else 0 }
            .thenBy { it.dir.count { c -> c == '/' } }
            .thenBy { it.path.lowercase(Locale.US) }

    private fun under(dir: String, preferDir: String): Boolean {
        if (preferDir.isBlank()) return true
        val d = dir.trim('/').lowercase(Locale.US)
        val p = preferDir.lowercase(Locale.US)
        return d == p || d.startsWith("$p/")
    }

    /** 目标目录的上一级；目标就是共享根时返回空串（= 共享根）。 */
    fun parentOf(remoteDir: String): String {
        val clean = remoteDir.trim().trim('/')
        if (clean.isBlank()) return ""
        val cut = clean.lastIndexOf('/')
        return if (cut <= 0) "" else clean.substring(0, cut)
    }

    fun isMedia(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return false
        return name.substring(dot + 1).lowercase(Locale.US) in MEDIA_EXT
    }
}
