package com.dsh.photobak.util

import android.content.Context
import android.net.Uri
import com.dsh.photobak.data.BackupIndex
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.domain.path.RemotePath
import com.dsh.photobak.scan.AlbumScanner
import com.dsh.photobak.scan.SourceScanner
import com.dsh.photobak.smb.SmbClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 「校验备份」的执行体：从 VerifyActivity 下沉（ui 层不再直接构造 SmbClient）。
 *
 * 流程：读任务与连接 → 扫本地源 → 与增量索引求交集 → 快速（列目录比对大小）
 * 或完整（读回 SHA-256）校验远端 → 输出报告。进度经 [onProgress]（已完成数, 总数）
 * 回调，由调用方决定如何展示（ui 层用 runOnUiThread 包一层）。
 */
class BackupVerifyRunner(
    private val context: Context,
    private val profileId: String,
    private val log: (String) -> Unit,
    private val onProgress: (Int, Int) -> Unit,
) {

    fun run(mode: BackupVerify.Mode): BackupVerify.Report {
        val profile = ProfileStore(context).find(profileId)
            ?: throw IllegalStateException("任务不存在")
        val connection = ConfigStore(context).loadConnection()
        if (!connection.isValid) throw IllegalStateException("连接信息不完整：请先在首页填写并保存 SMB 连接")
        val files = when (profile.sourceKind) {
            SourceKind.ALBUM -> AlbumScanner(context, log).scan(profile.albumId, profile.includeVideos)
            SourceKind.FOLDER -> SourceScanner(context, log).scan(
                Uri.parse(profile.sourceTreeUri), profile.includeVideos
            )
        }
        val index = BackupIndex(context, profile.id, IndexScope.of(profile), log)
        val indexed = files.filter { index.contains(it.indexKey) }
        val pendingLocal = files.size - indexed.size
        val targets = indexed.map {
            BackupVerify.Target(
                key = it.indexKey,
                remoteName = it.remoteName(),
                size = it.size,
                lastModified = it.lastModified,
                hash = index.hashOf(it.indexKey),
            )
        }
        if (targets.isEmpty()) {
            return BackupVerify.Report(mode, 0, 0, emptyList(), pendingLocal)
        }
        val smb = SmbClient(connection, log)
        val share = smb.resolveShare()
        val report = when (mode) {
            BackupVerify.Mode.FAST -> fastVerify(smb, share, profile, targets)
            BackupVerify.Mode.FULL -> fullVerify(smb, share, profile, targets)
        }
        return report.copy(pendingLocal = pendingLocal)
    }

    /**
     * 快速校验：先并行列完所有目标目录（最多 [VERIFY_THREADS] 路），再交给纯逻辑比对。
     * 分层布局下目标分散在几十个目录里，串行列目录的耗时 = 目录数 × 网络往返。
     */
    private fun fastVerify(
        smb: SmbClient,
        share: String,
        profile: BackupProfile,
        targets: List<BackupVerify.Target>,
    ): BackupVerify.Report {
        val groups = targets.groupBy {
            RemotePath.join(
                profile.remoteDir.trim().trim('/'),
                RemotePath.subDir(profile.layout, it.lastModified),
            )
        }
        val dirs = groups.keys.toList()
        val listings = ConcurrentHashMap<String, BackupVerify.DirSizes>()
        val completed = AtomicInteger(0)
        Parallel.map(dirs, VERIFY_THREADS) { dir ->
            val res = runCatching { smb.listFileSizes(share, dir) }
                .getOrDefault(BackupVerify.DirSizes.Unknown)
            listings[dir] = res
            val done = completed.addAndGet(groups[dir].orEmpty().size)
            onProgress(done, targets.size)
        }
        return BackupVerify.fast(
            targets, profile.remoteDir, profile.layout,
            listDir = { dir -> listings[dir] ?: BackupVerify.DirSizes.Unknown },
        )
    }

    /**
     * 完整校验：读回并计算 SHA-256 是带宽/往返混合瓶颈，多路并发读回可把
     * 等待往返的时间叠加起来（设备端单连接常跑不满 Wi-Fi）。
     */
    private fun fullVerify(
        smb: SmbClient,
        share: String,
        profile: BackupProfile,
        targets: List<BackupVerify.Target>,
    ): BackupVerify.Report {
        val paths = targets.map { BackupVerify.pathFor(profile.remoteDir, profile.layout, it) }
        val readbacks = ConcurrentHashMap<String, BackupVerify.ReadBack>()
        val done = AtomicInteger(0)
        Parallel.map(paths, VERIFY_THREADS) { path ->
            val rb = try {
                val digest = smb.digest(share, path)
                if (digest == null) BackupVerify.ReadBack.Missing
                else BackupVerify.ReadBack.Ok(digest.size, digest.sha256)
            } catch (t: Throwable) {
                BackupVerify.ReadBack.Failed(SmbErrors.describe(t).text)
            }
            readbacks[path] = rb
            val count = done.incrementAndGet()
            onProgress(count, paths.size)
        }
        return BackupVerify.full(
            targets, profile.remoteDir, profile.layout,
            read = { path -> readbacks[path] ?: BackupVerify.ReadBack.Failed("未读取到校验结果") },
        )
    }

    companion object {
        /** 校验时并行读远端（列目录/读回）的线程数：SMB 往返时延占主导，4 路足够。 */
        private const val VERIFY_THREADS = 4
    }
}
