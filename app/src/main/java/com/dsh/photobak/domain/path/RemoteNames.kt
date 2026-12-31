package com.dsh.photobak.domain.path

import java.util.Locale

/**
 * 远端目录文件名索引（纯 JVM）。
 *
 * 远端校验（[RemoteVerifier]）与「校验备份」快速模式（[BackupVerify]）都要回答
 * 同一个问题：这份文件在远端目录里吗？除了原名，还要认同名策略生成的
 * `名称 (1).jpg`、`名称 (2).jpg`。
 *
 * 旧实现给每个目标文件 new 一个正则，再和目录里所有名字逐一匹配——1000 项的
 * 目录一次校验就是 1000 次正则编译 + 百万级匹配，在手机上是数百毫秒到秒级。
 * 这里把一次目录列表预处理成「原名哈希表 + 重命名副本分桶」，单次查询 O(1)
 * 均摊（只有确实存在重命名副本时才遍历那个桶）。
 *
 * 匹配规则与原正则 `^stem \(\d+\)ext$` 完全等价（大小写不敏感）：
 * 副本名去掉末尾一处 ` (数字)` 后必须与原名完全相等。
 */
class RemoteNameIndex(names: Collection<String>) {

    /** 小写全名集合，用于原名直查。 */
    private val exact = HashSet<String>(names.size * 2)

    /** 去掉一处 ` (n)` 后缀后的基名（小写）→ 重命名副本名（小写，已排序）。 */
    private val byBase = HashMap<String, MutableList<String>>()

    init {
        for (raw in names) {
            val lower = raw.lowercase(Locale.US)
            if (!exact.add(lower)) continue
            val base = stripRenameSuffix(lower) ?: continue
            byBase.getOrPut(base) { ArrayList(2) }.add(lower)
        }
        for (bucket in byBase.values) bucket.sort()
    }

    /** 与原名完全一致（不区分大小写）的远端名；不存在返回 null。 */
    fun exactMatch(original: String): String? {
        val lower = original.lowercase(Locale.US)
        return if (lower in exact) lower else null
    }

    /** 形如 `名称 (n).扩展名` 的重命名副本（不含原名本身），按名称排序。 */
    fun renamedMatches(original: String): List<String> =
        byBase[original.lowercase(Locale.US)] ?: emptyList()

    /** 原名或重命名副本任一命中即算存在。 */
    fun contains(original: String): Boolean =
        exactMatch(original) != null || byBase.containsKey(original.lowercase(Locale.US))

    companion object {
        /**
         * 去掉名字末尾一处 ` (数字)` 后缀（位于扩展名之前），返回基名；不是重命名
         * 形态时返回 null。
         *
         * `img (1).jpg` → `img.jpg`；`img (12)` → `img`；`img(1).jpg`（无空格）→ null；
         * `img (1) (2).jpg` → `img (1).jpg`（只剥一层，多层后缀由调用方按原名再查）。
         */
        fun stripRenameSuffix(lower: String): String? {
            val dot = lower.lastIndexOf('.')
            val stemEnd = if (dot > 0) dot else lower.length
            if (stemEnd < 3 || lower[stemEnd - 1] != ')') return null
            val open = lower.lastIndexOf(" (", stemEnd - 2)
            if (open <= 0) return null
            val digits = lower.substring(open + 2, stemEnd - 1)
            if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
            return lower.substring(0, open) + lower.substring(stemEnd)
        }
    }
}
