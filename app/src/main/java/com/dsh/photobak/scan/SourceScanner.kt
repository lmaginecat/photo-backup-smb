package com.dsh.photobak.scan

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.dsh.photobak.data.SourceFile
import com.dsh.photobak.util.LogBus

/**
 * 扫描用户通过系统目录选择器（SAF）指定的目录树。
 *
 * 为什么不用 MediaStore：源目录必须由用户在系统选择器里点选，得到的是
 * 目录树 URI，而不是一个可以拼进 relative_path LIKE 的字符串。走
 * DocumentsContract 直接查询所选目录的子项，能精确圈定范围，也不会
 * 把其它目录里的照片混进来。
 *
 * 每个目录一次查询返回全部子项，所以 DCIM/Camera 这种大目录也只是一次
 * cursor 遍历，不会因为文件多而退化成 N 次查询。
 */
class SourceScanner(private val context: Context) {

    private data class Child(
        val uri: Uri,
        val name: String?,
        val mime: String?,
        val size: Long,
        val lastModified: Long,
        val isDir: Boolean,
    )

    fun scan(treeUri: Uri, includeVideos: Boolean): List<SourceFile> {
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }
            .getOrNull()
            ?: run {
                LogBus.log("源目录无效，请重新选择")
                return emptyList()
            }

        val rootUri = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        }.getOrNull() ?: return emptyList()

        val result = ArrayList<SourceFile>()

        fun walk(parent: Uri, relative: String, depth: Int) {
            if (depth > MAX_DEPTH) return
            listChildren(parent, treeUri).forEach { child ->
                val name = child.name
                if (name.isNullOrBlank() || name.startsWith(".")) return@forEach
                val childRelative = if (relative.isBlank()) name else "$relative/$name"

                if (child.isDir) {
                    walk(child.uri, childRelative, depth + 1)
                    return@forEach
                }

                val mime = child.mime.orEmpty()
                val isVideo = mime.startsWith("video/")
                val isImage = mime.startsWith("image/")
                if (!isImage && !isVideo) return@forEach
                if (isVideo && !includeVideos) return@forEach
                if (child.size <= 0) return@forEach

                result.add(
                    SourceFile(
                        uri = child.uri,
                        displayName = name,
                        size = child.size,
                        lastModified = child.lastModified,
                        relativePath = childRelative,
                        isVideo = isVideo,
                    )
                )
            }
        }

        runCatching { walk(rootUri, "", 0) }.onFailure {
            LogBus.log("扫描中断：${it.javaClass.simpleName} ${it.message}")
        }

        return result.sortedBy { it.lastModified }
    }

    private fun listChildren(parent: Uri, treeUri: Uri): List<Child> {
        val childrenUri = runCatching {
            DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getDocumentId(parent)
            )
        }.getOrNull() ?: return emptyList()

        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        val children = ArrayList<Child>()
        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    val mime = cursor.getString(2)
                    children.add(
                        Child(
                            uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                            name = cursor.getString(1),
                            mime = mime,
                            size = cursor.getLong(3),
                            lastModified = cursor.getLong(4),
                            isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        )
                    )
                }
            }
        }.onFailure {
            LogBus.log("读取目录失败：${it.javaClass.simpleName} ${it.message}")
        }
        return children
    }

    private companion object {
        const val MAX_DEPTH = 8
    }
}
