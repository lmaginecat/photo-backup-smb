package com.dsh.photobak.engine

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.domain.dedup.DedupSafety
import com.dsh.photobak.domain.dedup.RemoteDedup
import com.dsh.photobak.util.DedupLedger
import com.dsh.photobak.util.DedupPending
import com.dsh.photobak.util.RecycleBin
import com.dsh.photobak.util.SmbErrors

/**
 * 跨目录去重的执行部分：扫描「目标目录的上一级」→ 算计划 → 逐条删除/移回收站。
 *
 * 从 v1 `BackupEngine.dedupRemote` / `cleanupRecycle` 搬出，判定规则仍在
 * [RemoteDedup] / [DedupSafety] / [RecycleBin]，本类只负责编排与副作用。
 * 范围、安全闸、回收站、跳过本轮刚上传项等口径逐条保持一致。
 */
internal class DedupRunner(
    private val smb: EngineSmb,
    private val share: String,
    private val profile: BackupProfile,
    /** 本轮刚写上去的远端路径（经 [DedupLedger.normalize] 归一化），命中则跳过不删。 */
    private val justUploaded: Set<String>,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
    private val onPhase: () -> Unit,
    private val checkpoint: suspend () -> Unit,
    private val dedupPending: EngineDedupPending,
    private val onBlocked: (Int) -> Unit,
    private val onDeleted: (RemoteDedup.Delete, String?) -> Unit,
) {

    /** @return 实际删除/归档的副本数 */
    suspend fun run(): Int {
        val target = profile.remoteDir.trim().trim('/')
        val root = RemoteDedup.parentOf(target)
        val recycle = profile.dedupRecycle

        onPhase()
        if (recycle) cleanupRecycle()
        log("去重：比对 ${if (root.isEmpty()) "共享根目录" else root}（目标目录的上一级）")

        val scan = smb.scanFiles(share, root)
        // 去重扫描可能遍历上千文件；用户点了停止/暂停时不要在扫描里继续跑完
        checkpoint()
        if (scan.files.isEmpty()) {
            log(
                "去重：目录内没有可比对的文件" +
                    if (scan.failedDirs > 0) "（${scan.failedDirs} 个目录读取失败）" else ""
            )
            return 0
        }

        val plan = RemoteDedup.plan(
            files = scan.files.map {
                RemoteDedup.Entry(
                    path = it.path,
                    size = it.size,
                    createdAt = it.createdAt,
                    modifiedAt = it.modifiedAt,
                )
            },
            preferDir = target,
        )
        log(
            "去重：扫描 ${scan.dirs} 个目录、${scan.files.size} 个文件，命中 ${plan.groups} 组重复" +
                if (scan.truncated) "（已达扫描上限，本轮只处理已扫描部分）" else ""
        )
        if (plan.count == 0) {
            log("去重：没有需要清理的重复副本")
            return 0
        }

        // 安全闸：批量清理先挂起等确认；用户确认过（且本轮数量未超过确认时）才继续
        DedupSafety.evaluate(plan)?.let { verdict ->
            val approved = dedupPending.consumeApproval(profile.id, plan.count, clock())
            if (!approved) {
                dedupPending.save(
                    DedupPending(
                        profileId = profile.id,
                        profileName = profile.name,
                        share = share,
                        remoteDir = target,
                        deleteCount = plan.count,
                        groups = plan.groups,
                        samplePaths = plan.deletes.take(5).map { it.path },
                        createdAt = clock(),
                    )
                )
                onBlocked(plan.count)
                log("去重安全闸：${verdict.message}")
                return 0
            }
            log("去重安全闸：用户已确认，继续处理 ${plan.count} 项重复副本")
        }

        val day = RecycleBin.dayStamp(clock())
        var removed = 0
        for (item in plan.deletes) {
            // 去重删除也可能很多（上限 500）；暂停时同样要在两份之间停住
            checkpoint()
            if (DedupLedger.normalize(item.path) in justUploaded) {
                log("– 去重跳过本轮刚上传的 ${item.path}（保留另一份，下轮再处理）")
                continue
            }
            var recycledTo: String? = null
            val result: Result<Unit> = if (recycle) {
                try {
                    // 目标重名时换一个带序号的名字，绝不覆盖回收站里已有的旧副本
                    val dest = RecycleBin.targetPath(item.path, day) { candidate ->
                        // 探测异常直接向上抛（宁可本轮不移动，也不在不知道是否重名时覆盖旧归档）
                        smb.exists(share, candidate)
                    }
                    smb.moveFile(share, item.path, dest)
                    recycledTo = dest
                    Result.success(Unit)
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            } else {
                runCatching { smb.deleteFile(share, item.path) }
            }
            val error = result.exceptionOrNull()
            if (error == null) {
                removed++
                if (recycledTo != null) {
                    log("– 去重移入回收站 ${item.path} → $recycledTo（保留 ${item.keeperPath}）")
                } else {
                    log("– 去重删除 ${item.path}（保留 ${item.keeperPath}）")
                }
                onDeleted(item, recycledTo)
            } else {
                log(
                    "✗ 去重${if (recycle) "移入回收站" else "删除"}失败 ${item.path}：" +
                        SmbErrors.describe(error).text
                )
            }
        }

        log(
            "去重完成：${if (recycle) "移入回收站" else "删除"} $removed 项重复副本" +
                if (plan.truncated) "（已达单轮上限 ${RemoteDedup.DEFAULT_LIMIT} 项，剩余下次继续）" else ""
        )
        return removed
    }

    /**
     * 清理回收站里超过保留期的日期目录。失败只记日志（例如老共享没有回收站目录），
     * 绝不能影响本轮备份与去重。
     */
    private fun cleanupRecycle() {
        val exists = runCatching { smb.dirExists(share, RecycleBin.ROOT) }.getOrDefault(false)
        if (!exists) return
        val today = RecycleBin.dayStamp(clock())
        val dirs = runCatching { smb.listDirs(share, RecycleBin.ROOT) }.getOrNull() ?: return
        var removed = 0
        for (entry in dirs) {
            if (!RecycleBin.isExpired(entry.name, today)) continue
            val path = "${RecycleBin.ROOT}/${entry.name}"
            if (!RecycleBin.isOwnedPath(path)) continue
            runCatching { smb.deleteTree(share, path) }
                .onSuccess {
                    removed++
                    log("回收站：已删除过期归档 $path")
                }
                .onFailure {
                    log("回收站清理失败 $path：${it.javaClass.simpleName} ${it.message ?: ""}".trim())
                }
        }
        if (removed > 0) log("回收站：共清理 $removed 个超过 ${RecycleBin.KEEP_DAYS} 天的归档目录")
    }
}
