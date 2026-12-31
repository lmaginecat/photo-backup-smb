package com.dsh.photobak.domain.album

/**
 * 相册已备份进度（纯 JVM）：相册选择器上显示「已备份 812/900」与角标。
 */
object AlbumProgress {

    data class Result(val total: Int, val backedUp: Int) {
        val complete: Boolean get() = total > 0 && backedUp >= total

        fun text(): String = "已备份 ${backedUp.coerceAtMost(total)}/$total"

        /** 网格封面角标；完全没备份过时不显示。 */
        fun badge(): String = when {
            total <= 0 || backedUp <= 0 -> ""
            complete -> "✓ 已全部备份"
            else -> "已备份 $backedUp/$total"
        }
    }

    /**
     * @param total 相册内媒体总数（图片+视频，与相册真实内容一致）
     * @param keys 该相册每个媒体文件的增量索引键
     * @param backedUpKeys 所有指向该相册的任务索引键并集
     */
    fun compute(total: Int, keys: Collection<String>, backedUpKeys: Set<String>): Result {
        val backed = keys.count { it in backedUpKeys }.coerceAtMost(total.coerceAtLeast(0))
        return Result(total = total.coerceAtLeast(0), backedUp = backed)
    }
}
