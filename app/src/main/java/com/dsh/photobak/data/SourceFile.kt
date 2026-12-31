package com.dsh.photobak.data

import android.net.Uri
import com.dsh.photobak.domain.path.RemotePath
import java.util.Locale

/**
 * 一条待备份的媒体记录，来自 SAF 目录扫描或 MediaStore 相册扫描。
 *
 * indexKey 用于增量判定：内容 URI + 大小 + 修改时间。
 * 三者任一变化都会被视为「新文件」，足以覆盖重拍、编辑、替换等场景，
 * 又不需要对每个文件算哈希。
 *
 * 远端文件名保留手机上的原始名称——相册备份的价值之一就是"还是那张照片"，
 * 加时间戳前缀会让用户在资源管理器里认不出文件。同名冲突由
 * [ConflictPolicy] 在远端侧处理，比改名更可控。
 */
data class SourceFile(
    val uri: Uri,
    val displayName: String,
    val size: Long,
    val lastModified: Long,
    val relativePath: String,
    val isVideo: Boolean,
) {
    val indexKey: String
        get() = "$uri:$size:$lastModified"

    fun remoteName(): String = RemotePath.sanitize(displayName)

    fun sizeText(): String = when {
        size >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", size / 1024.0 / 1024.0)
        size >= 1024 -> String.format(Locale.US, "%.0f KB", size / 1024.0)
        else -> "$size B"
    }
}
