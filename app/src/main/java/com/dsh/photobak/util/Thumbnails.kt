package com.dsh.photobak.util

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size

/**
 * 相册封面缩略图加载。
 *
 * 不用 `loadThumbnail` 解图片（API 29+ 才有）：相册选择器要兼容到 Android 8，
 * 这里用 inJustDecodeBounds 读尺寸后按 2 的幂降采样解码，既不会把 4000px
 * 的原图整个读进内存，也不需要额外的版本分支。
 *
 * 视频封面另走一条路：`BitmapFactory` 对视频 URI 只会返回 null（不是图片），
 * 必须让媒体库给一帧。相册里全是视频时（例如 Movies 目录）没有图片可当封面，
 * 缺了这段就会出现整块空白卡片。
 */
object Thumbnails {

    fun load(context: Context, uri: Uri, targetPx: Int): Bitmap? {
        val resolver = context.contentResolver

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return videoFrame(context, uri, targetPx)
        }

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetPx || bounds.outHeight / (sample * 2) >= targetPx) {
            sample *= 2
        }

        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        }.getOrNull()
    }

    /** 向媒体库要一帧视频缩略图。取不到就返回 null，卡片留占位底色。 */
    private fun videoFrame(context: Context, uri: Uri, targetPx: Int): Bitmap? {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return runCatching {
                resolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
            }.getOrNull()
        }
        // API 26-28 没有 loadThumbnail，只能用已废弃的 Thumbnails.getThumbnail。
        val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: return null
        @Suppress("DEPRECATION")
        return runCatching {
            MediaStore.Video.Thumbnails.getThumbnail(
                resolver, id, MediaStore.Video.Thumbnails.MINI_KIND, null
            )
        }.getOrNull()
    }
}
