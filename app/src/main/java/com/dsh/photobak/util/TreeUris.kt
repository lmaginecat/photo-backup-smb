package com.dsh.photobak.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/**
 * SAF 目录树 URI 的小工具：持久化授权 + 生成可读名称。
 */
object TreeUris {

    /** 持久化读权限，否则重启后目录访问会被拒。 */
    fun persistRead(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
        true
    }.getOrDefault(false)

    /**
     * 把 tree URI 转成给人看的路径，例如
     * content://.../tree/primary%3ADCIM%2FCamera → 内部存储/DCIM/Camera
     */
    fun label(uri: Uri): String {
        val documentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }
            .getOrNull().orEmpty()
        if (documentId.isBlank()) return uri.toString()

        val parts = documentId.split(":", limit = 2)
        val volume = parts[0]
        val path = parts.getOrElse(1) { "" }
        val volumeName = if (volume.equals("primary", ignoreCase = true)) {
            "内部存储"
        } else {
            "存储卡($volume)"
        }
        return if (path.isBlank()) volumeName else "$volumeName/$path"
    }
}
