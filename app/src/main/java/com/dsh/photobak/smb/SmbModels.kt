package com.dsh.photobak.smb

import com.dsh.photobak.data.FileAction

/** 远程目录浏览用的条目。 */
data class SmbEntry(
    val name: String,
    val isDirectory: Boolean,
)

/** 递归扫描到的一个远端文件，字段刚好够做去重判定。 */
data class RemoteFile(
    /** 相对共享根的完整路径，例如 `PhotoBackup/Camera/IMG_0001.jpg`。 */
    val path: String,
    val size: Long,
    /** 远端创建时间；服务器不提供时为 0。 */
    val createdAt: Long,
    val modifiedAt: Long,
)

/** 递归扫描结果。截断时必须显式告知，否则用户会以为"没有重复"。 */
data class RemoteScan(
    val files: List<RemoteFile>,
    val dirs: Int,
    val failedDirs: Int,
    val truncated: Boolean,
)

/** 单文件上传结果。跳过也是一种正常结果，不是异常。 */
data class UploadResult(
    val action: FileAction,
    val remotePath: String,
    val message: String = "",
    /** 本次上传边传边算出的内容 SHA-256（小写十六进制）；跳过/失败时为 null。 */
    val sha256: String? = null,
    /** 本次从远端已有 `.part` 续传的起始字节数；0 表示从头上传。 */
    val resumedFrom: Long = 0L,
)

/** 远端读回校验结果：字节数 + SHA-256。 */
data class RemoteDigest(
    val size: Long,
    val sha256: String,
)

/**
 * 上传源的纯数据视图：与 Android 的 `SourceFile`（带 `Uri`）解耦，
 * 让写路径可以在纯 JVM 单测里用假文件驱动。
 */
data class SmbUploadSource(
    val displayName: String,
    val size: Long,
    val lastModified: Long,
    /** 源文件身份串（内容 URI），与大小/时间一起生成稳定 `.part` token。 */
    val token: String,
)
