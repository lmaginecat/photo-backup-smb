package com.dsh.photobak.scan

/**
 * 把 MediaStore 的逐条媒体记录汇总成相册摘要。
 *
 * 抽成纯 Kotlin（不碰 ContentResolver / Uri）是为了能在 JVM 单测里直接跑：
 * 相册计数出错属于"看起来一切正常、数字却不对"的问题，必须能用断言兜住。
 *
 * **关键约定：图片和视频都计入总数。**
 * 相册预览回答的是"这个相册里到底有什么"，与任务是否勾选「含视频」无关。
 * 早期版本把 `includeVideos`（任务的备份范围）直接透到统计里，导致用户
 * 勾掉「含视频」时，混合相册（3 视频 + 4 图片）只显示「4 张图片」，
 * 视频在预览里彻底消失，用户根本无从判断要不要打开那个开关。
 */
class AlbumAggregator {

    /**
     * 聚合结果。封面用 `mediaId + isVideo` 而不是 Uri：
     * 本类不依赖 Android 类型，URI 由 [AlbumScanner] 负责拼。
     */
    data class Draft(
        val bucketId: Long,
        val name: String,
        val imageCount: Int,
        val videoCount: Int,
        val latestModified: Long,
        val coverMediaId: Long,
        val coverIsVideo: Boolean,
        val relativePath: String,
    ) {
        val total: Int get() = imageCount + videoCount
    }

    private class Bucket(val id: Long) {
        var displayName = ""
        var relativePath = ""
        var imageCount = 0
        var videoCount = 0

        // 用 MIN_VALUE 而不是 0 做初值：DATE_MODIFIED 为 0 的记录（老文件、
        // 某些同步工具写入的）也是合法的一条，不该因此拿不到封面。
        var latestImageMillis = Long.MIN_VALUE
        var latestVideoMillis = Long.MIN_VALUE
        var latestImageId = 0L
        var latestVideoId = 0L
    }

    private val buckets = LinkedHashMap<Long, Bucket>()

    /**
     * 记一条媒体。
     *
     * @param bucketId MediaStore 的 `bucket_id`。是路径哈希，**负数完全合法**
     *   （真机上 DCIM/Camera 常为负数），这里不做任何符号判断。
     * @param displayName `bucket_display_name`，可能为空，构建时再回退到路径末段。
     * @param modifiedMillis 已换算成毫秒的修改时间。
     * @param mediaId MediaStore `_ID`，用于拼封面 URI；0 表示没有。
     */
    fun add(
        bucketId: Long,
        displayName: String?,
        relativePath: String,
        modifiedMillis: Long,
        isVideo: Boolean,
        mediaId: Long,
    ) {
        val bucket = buckets.getOrPut(bucketId) { Bucket(bucketId) }

        // 同一 bucket 的 display_name 应当一致；取第一条非空值即可，
        // 后面可能出现同名字段缺失的记录（例如某些第三方相册）。
        if (bucket.displayName.isBlank() && !displayName.isNullOrBlank()) {
            bucket.displayName = displayName
        }
        if (bucket.relativePath.isBlank() && relativePath.isNotBlank()) {
            bucket.relativePath = relativePath
        }

        if (isVideo) {
            bucket.videoCount++
            if (modifiedMillis > bucket.latestVideoMillis) {
                bucket.latestVideoMillis = modifiedMillis
                bucket.latestVideoId = mediaId
            }
        } else {
            bucket.imageCount++
            if (modifiedMillis > bucket.latestImageMillis) {
                bucket.latestImageMillis = modifiedMillis
                bucket.latestImageId = mediaId
            }
        }
    }

    /** 汇总成相册列表，按最近有内容的时间倒序（与系统相册应用一致）。 */
    fun build(): List<Draft> = buckets.values
        .map { bucket ->
            val latest = maxOf(bucket.latestImageMillis, bucket.latestVideoMillis)
            // 封面优先用最新的一张图片：视频封面走 BitmapFactory 解不出位图，
            // 会把卡片留白。整个相册只有视频时才退而用最新的视频。
            val coverIsVideo = bucket.latestImageId == 0L && bucket.latestVideoId != 0L
            Draft(
                bucketId = bucket.id,
                name = resolveName(bucket),
                imageCount = bucket.imageCount,
                videoCount = bucket.videoCount,
                latestModified = latest,
                coverMediaId = if (coverIsVideo) bucket.latestVideoId else bucket.latestImageId,
                coverIsVideo = coverIsVideo,
                relativePath = bucket.relativePath,
            )
        }
        .sortedByDescending { it.latestModified }

    private fun resolveName(bucket: Bucket): String =
        bucket.displayName.takeIf { it.isNotBlank() }
            ?: bucket.relativePath.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: "未命名相册"
}
