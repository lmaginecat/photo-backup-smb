package com.dsh.photobak.smb

import android.content.ContentResolver
import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.Layout
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.data.SourceFile
import com.dsh.photobak.domain.plan.StallGuard
import com.dsh.photobak.util.BackupVerify
import com.dsh.photobak.util.DirListing
import com.dsh.photobak.util.LogBus

/**
 * jcifs-ng 封装（SMB2/SMB3，禁用 SMB1）的对外外观。
 *
 * 内部已拆为三层：[SmbGateway]（连接/URL/缓存/共享解析）、[SmbReader]（只读）、
 * [SmbWriter]（上传/删除/移动）。本类只做签名转接，保持 v1.7.1 的公开 API 不变。
 */
class SmbClient(private val connection: SmbConnection) {

    private val gateway = SmbGateway(connection, JcifsSmbFs(connection)) { LogBus.log(it) }
    private val reader = SmbReader(gateway)
    private val writer = SmbWriter(gateway, reader)

    fun listShares(): List<String> = gateway.listShares()

    /** 返回可用的共享名。配置值不可用时自动匹配 sdX# 形态的共享。 */
    fun resolveShare(): String = gateway.resolveShare()

    /** 列出共享内某个目录下的子目录（不含文件）。path 为空表示共享根。 */
    fun listDirs(share: String, path: String): List<SmbEntry> = reader.listDirs(share, path)

    fun dirExists(share: String, path: String): Boolean = reader.dirExists(share, path)

    /** 共享内某个相对路径是否存在（连接/权限失败向上抛）。 */
    fun exists(share: String, path: String): Boolean = reader.exists(share, path)

    /** 目录内是否有任何条目（文件或子目录）。 */
    fun isDirEmpty(share: String, path: String): Boolean = reader.isDirEmpty(share, path)

    /** 列出目录下的文件名（不含子目录，不含 `.`/`..`）。 */
    fun listFileNames(share: String, path: String): DirListing = reader.listFileNames(share, path)

    /** 递归列出 [root] 下的所有文件，供跨目录去重使用。 */
    fun scanFiles(
        share: String,
        root: String,
        maxDepth: Int = 8,
        maxFiles: Int = 20_000,
    ): RemoteScan = reader.scanFiles(share, root, maxDepth, maxFiles)

    /** 共享所在卷的剩余字节数；查不到返回 null。 */
    fun availableBytes(share: String): Long? = reader.availableBytes(share)

    /** 列出目录下文件的「名称小写 → 字节数」，供快速校验使用。 */
    fun listFileSizes(share: String, path: String): BackupVerify.DirSizes =
        reader.listFileSizes(share, path)

    /** 读回远端文件计算 SHA-256；文件不存在返回 null。 */
    fun digest(share: String, path: String): RemoteDigest? = reader.digest(share, path)

    /** 删除远端单个文件。路径相对共享根。 */
    fun deleteFile(share: String, path: String) = writer.deleteFile(share, path)

    /** 同共享内移动文件（SMB2 服务端原子改名）。 */
    fun moveFile(share: String, fromPath: String, toPath: String) =
        writer.moveFile(share, fromPath, toPath)

    /** 递归删除目录及其全部内容。 */
    fun deleteTree(share: String, path: String) = writer.deleteTree(share, path)

    /** 清理目录内过期的残留 `.part` 临时文件；返回删除数。 */
    fun cleanupStaleParts(
        share: String,
        dir: String,
        maxAgeMs: Long,
        now: Long = System.currentTimeMillis(),
    ): Int = writer.cleanupStaleParts(share, dir, maxAgeMs, now)

    /** 只允许删除空目录，避免误删已有备份。 */
    fun deleteEmptyDir(share: String, path: String) = writer.deleteEmptyDir(share, path)

    /** 创建目录（支持多级），返回规范化后的相对路径。 */
    fun createDir(share: String, path: String): String = writer.createDir(share, path)

    /**
     * 上传单个文件。
     *
     * 路径 = 任务目标目录 + 按 [layout] 与拍摄时间算出的子目录；文件名保留手机上
     * 的原始名称，远端已有同名文件时按 [policy] 跳过 / 覆盖 / 重命名。
     */
    fun upload(
        file: SourceFile,
        share: String,
        remoteBase: String,
        layout: Layout,
        policy: ConflictPolicy,
        resolver: ContentResolver,
        /** 已写入远端的字节数，每 128 KB 回调一次。 */
        onBytes: ((Long) -> Unit)? = null,
        /** 手动暂停检查点：每 128 KB 写入前调用一次。 */
        checkpoint: (() -> Unit)? = null,
        /** 卡死看门狗阈值：超过这么久没有字节推进就中止当前文件（0 或负数禁用）。 */
        stallMs: Long = StallGuard.DEFAULT_LIMIT_MS,
    ): UploadResult {
        val source = SmbUploadSource(
            displayName = file.displayName,
            size = file.size,
            lastModified = file.lastModified,
            token = file.uri.toString(),
        )
        return writer.upload(
            source = source,
            share = share,
            remoteBase = remoteBase,
            layout = layout,
            policy = policy,
            openInput = { resolver.openInputStream(file.uri) },
            onBytes = onBytes,
            checkpoint = checkpoint,
            stallMs = stallMs,
        )
    }
}
