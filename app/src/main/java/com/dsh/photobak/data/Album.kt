package com.dsh.photobak.data

import android.net.Uri

/**
 * 系统相册（MediaStore bucket）的摘要，用于相册选择器。
 *
 * [coverUri] 取该相册里最新一张图片的缩略 URI（只有视频的相册才用视频），
 * [latestModified] 取图片/视频中最新的一条，排序按最近有内容的相册靠前——
 * 与系统相册应用的顺序一致。
 *
 * [count] 由 [imageCount] + [videoCount] 推导，而不是独立字段：
 * 总数和明细不可能再对不上（早期版本就是两个口径，视频被漏算）。
 */
data class Album(
    val bucketId: Long,
    val name: String,
    /** 图片张数。 */
    val imageCount: Int,
    /** 视频个数。 */
    val videoCount: Int,
    val coverUri: Uri?,
    val latestModified: Long,
    /** 媒体库里的相对路径（如 `DCIM/Camera/`），用于同名相册消歧。 */
    val relativePath: String = "",
) {
    /** 相册内的媒体总数。**图片和视频都算**，与任务的「含视频」开关无关。 */
    val count: Int
        get() = imageCount + videoCount

    val hasVideo: Boolean
        get() = videoCount > 0

    val countText: String
        get() = "$count 项"

    /**
     * 选择器第二行：总数 + 图片/视频明细 + 路径。
     *
     * 明细只在有视频时出现（纯图片相册多一行字毫无信息量）；
     * 路径后置，被截断时先丢路径。根目录下的媒体 `relative_path` 就是 `/`，
     * 归一化后为空——此时整段路径都不输出，别留一个悬空的 ` · `。
     */
    val metaText: String
        get() = buildString {
            append(countText)
            if (videoCount > 0) {
                append(" · ")
                if (imageCount > 0) append("$imageCount 图 ")
                append("$videoCount 视频")
            }
            val dir = relativePath.trimEnd('/')
            if (dir.isNotBlank()) append(" · $dir")
        }
}
