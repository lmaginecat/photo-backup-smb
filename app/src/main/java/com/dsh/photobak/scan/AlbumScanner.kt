package com.dsh.photobak.scan

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.dsh.photobak.data.Album
import com.dsh.photobak.data.SourceFile
import com.dsh.photobak.util.LogBus

/**
 * 相册（MediaStore bucket）枚举与内容扫描。
 *
 * 与 [SourceScanner] 的区别是取数通道不同：
 * - 相册走 MediaStore，一次 query 就能拿到"有哪些相册、每个多少项、封面是哪张"，
 *   用户点一下即可开任务，不用过系统目录选择器；
 * - 目录走 SAF，能覆盖没有被登记成相册的目录（下载、微信、自建目录）。
 *
 * 权限：Android 13+ 需要 READ_MEDIA_IMAGES（含视频时另需 READ_MEDIA_VIDEO），
 * 旧版本需要 READ_EXTERNAL_STORAGE。缺权限时 query 会抛 SecurityException，
 * 这里不吞掉，交给界面提示用户授权或改用目录模式。
 */
class AlbumScanner(private val context: Context) {

    /**
     * 用字面量而不是 `COL_BUCKET_ID`：后者是 API 29 才加的
     * 常量，写常量名会让 IDE/lint 以为要 29+，实际值就是这三个字符串。
     */
    private companion object {
        const val COL_BUCKET_ID = "bucket_id"
        const val COL_BUCKET_NAME = "bucket_display_name"
        const val COL_RELATIVE_PATH = "relative_path"

        /**
         * `albumId == 0` 是「未选择相册」的哨兵值（[com.dsh.photobak.data.BackupProfile]
         * 的默认值），也用于这里的入参校验。
         *
         * 注意：**不能用 `<= 0` 判断无效**。MediaStore 的 bucket_id 是「路径哈希」，
         * 在真机上大量为负数。早期版本写 `bucketId <= 0L` 会把它们整片过滤掉，
         * 表现为相册列表只显示正数 id 的那几个。
         */
        const val NO_ALBUM = 0L
    }

    /**
     * 列出所有相册，按最近活动时间倒序。
     *
     * **图片和视频一律都查、都计数**——相册预览展示的是相册的真实内容，
     * 不能被任务上的「含视频」开关裁剪。任务范围由 [scan] 的 `includeVideos` 决定，
     * 两者不能混用（混用会让"3 视频 + 4 图片"的相册只显示 4 项）。
     */
    fun listAlbums(): List<Album> {
        val aggregator = AlbumAggregator()
        collect(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, isVideo = false, into = aggregator)

        // Android 13+ 用户可能只授予「照片」而拒绝「视频」。这时视频查询会抛
        // SecurityException，但图片相册依然可用——不能整体失败，只能在日志里讲明
        // "数量不含视频"，否则用户又会看到对不上的数字。
        runCatching {
            collect(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, isVideo = true, into = aggregator)
        }.onFailure { error ->
            LogBus.log("读取视频失败，相册数量仅统计图片：${error.javaClass.simpleName} ${error.message}")
        }

        return aggregator.build().map { it.toAlbum() }
    }

    /** 相册是否还存在。换机、清空相册、存储重挂载后 bucketId 可能失效。 */
    fun albumExists(bucketId: Long): Boolean {
        if (bucketId == NO_ALBUM) return false
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${COL_BUCKET_ID} = ?"
        val args = arrayOf(bucketId.toString())

        val inImages = runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, selection, args, null
            )?.use { it.moveToFirst() } ?: false
        }.getOrDefault(false)
        if (inImages) return true

        return runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selection, args, null
            )?.use { it.moveToFirst() } ?: false
        }.getOrDefault(false)
    }

    /** 扫描指定相册内的图片（可选视频），按修改时间升序——先传老的，时间线更自然。 */
    fun scan(bucketId: Long, includeVideos: Boolean): List<SourceFile> {
        if (bucketId == NO_ALBUM) return emptyList()
        val files = ArrayList<SourceFile>()
        files += queryFiles(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, bucketId, isVideo = false)
        if (includeVideos) {
            files += queryFiles(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, bucketId, isVideo = true)
        }
        return files.sortedBy { it.lastModified }
    }

    /**
     * 全库一次遍历：返回「bucketId → 该相册全部媒体（图片+视频）的增量索引键」。
     *
     * 给相册选择器的「已备份 x/y」用。旧实现按相册逐个 query（每个相册图片、视频
     * 各查一次，30 个相册就是 60 次查询），这里图片、视频各扫一遍全库就够，
     * 查询次数固定为 2 次，与相册数量无关。
     *
     * 索引键口径与 [SourceFile.indexKey] 严格一致（`URI:size:修改时间`），
     * 同样跳过 size<=0 的记录——它们不会被备份，也不该出现在进度分子里。
     */
    fun indexKeysByBucket(): Map<Long, List<String>> {
        val out = HashMap<Long, ArrayList<String>>()
        fun collectKeys(collection: Uri) {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                COL_BUCKET_ID,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
            )
            // 不需要排序：只做「按相册分组 + 算键」
            context.contentResolver.query(collection, projection, null, null, null)?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val bucketIndex = cursor.getColumnIndexOrThrow(COL_BUCKET_ID)
                val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val modifiedIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                while (cursor.moveToNext()) {
                    if (cursor.isNull(bucketIndex)) continue
                    val size = if (cursor.isNull(sizeIndex)) 0L else cursor.getLong(sizeIndex)
                    if (size <= 0L) continue
                    val mediaId = cursor.getLong(idIndex)
                    val uri = ContentUris.withAppendedId(collection, mediaId)
                    val key = "$uri:$size:${cursor.getLong(modifiedIndex) * 1000L}"
                    out.getOrPut(cursor.getLong(bucketIndex)) { ArrayList() }.add(key)
                }
            }
        }
        collectKeys(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
        runCatching { collectKeys(MediaStore.Video.Media.EXTERNAL_CONTENT_URI) }
            .onFailure { error ->
                LogBus.log("读取视频失败，已备份进度仅统计图片：${error.javaClass.simpleName} ${error.message}")
            }
        return out
    }

    private fun collect(collection: Uri, isVideo: Boolean, into: AlbumAggregator) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            COL_BUCKET_ID,
            COL_BUCKET_NAME,
            MediaStore.MediaColumns.DATE_MODIFIED,
            COL_RELATIVE_PATH,
        )
        val sort = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        context.contentResolver.query(collection, projection, null, null, sort)?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val bucketIndex = cursor.getColumnIndexOrThrow(COL_BUCKET_ID)
            val nameIndex =
                cursor.getColumnIndexOrThrow(COL_BUCKET_NAME)
            val modifiedIndex =
                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val pathIndex = cursor.getColumnIndex(COL_RELATIVE_PATH)

            while (cursor.moveToNext()) {
                // 只跳过「没有 bucket」的记录（数据库为 NULL），不按符号判断：
                // bucket_id 是路径哈希，负数完全合法。
                if (cursor.isNull(bucketIndex)) continue
                val mediaId = cursor.getLong(idIndex)
                val bucketId = cursor.getLong(bucketIndex)
                val relativePath =
                    if (pathIndex >= 0) cursor.getString(pathIndex).orEmpty() else ""

                into.add(
                    bucketId = bucketId,
                    displayName = cursor.getString(nameIndex),
                    relativePath = relativePath,
                    modifiedMillis = cursor.getLong(modifiedIndex) * 1000L,
                    isVideo = isVideo,
                    mediaId = mediaId,
                )
            }
        }
    }

    private fun AlbumAggregator.Draft.toAlbum(): Album = Album(
        bucketId = bucketId,
        name = name,
        imageCount = imageCount,
        videoCount = videoCount,
        // mediaId 从 1 开始，0 只可能是"没有封面"（见 AlbumAggregator.Draft）。
        coverUri = if (coverMediaId == 0L) {
            null
        } else {
            ContentUris.withAppendedId(
                if (coverIsVideo) {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                },
                coverMediaId,
            )
        },
        latestModified = latestModified,
        relativePath = relativePath,
    )

    private fun queryFiles(collection: Uri, bucketId: Long, isVideo: Boolean): List<SourceFile> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val selection = "${COL_BUCKET_ID} = ?"
        val args = arrayOf(bucketId.toString())

        val result = ArrayList<SourceFile>()
        context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val modifiedIndex =
                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)

            while (cursor.moveToNext()) {
                val mediaId = cursor.getLong(idIndex)
                val size = if (cursor.isNull(sizeIndex)) 0L else cursor.getLong(sizeIndex)
                if (size <= 0L) continue // 0 字节多为占位/损坏记录，传上去也没意义

                val name = cursor.getString(nameIndex)?.takeIf { it.isNotBlank() } ?: "media_$mediaId"
                result.add(
                    SourceFile(
                        uri = ContentUris.withAppendedId(collection, mediaId),
                        displayName = name,
                        size = size,
                        lastModified = cursor.getLong(modifiedIndex) * 1000L,
                        relativePath = "",
                        isVideo = isVideo,
                    )
                )
            }
        }
        return result
    }
}
