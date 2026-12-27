package com.dsh.photobak.util

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.SourceKind

/**
 * 增量清单的「作用域」。
 *
 * 清单里只记「这个文件传过了」，而"传过了"永远是相对**源 + 目标目录 + 目录结构**说的：
 * 换一个相册、把目标目录从 A 改到 B、把平铺改成按日期分层，旧清单立刻失去意义——
 * 继续沿用就会把文件全判成"已备份"，远端明明一个都没有。
 *
 * 所以清单文件里存一份作用域签名，不匹配就整份作废（下一轮当首次备份处理）。
 * 这正是"执行期间可以随便编辑任务"的前提：改配置不会打断当前这轮（它用的是开始时
 * 的快照），但下一次执行会按新配置重新建账，不会出现"改了目录却显示已备份"。
 *
 * 老版本清单没有这个字段，按**接管**处理而不是作废：否则升级一次就要把整个相册
 * 重传一遍。只有明确读到"有值且不相同"才算真的变更。
 */
object IndexScope {

    /** 影响增量语义的字段签名：源、目标目录、远端目录结构。 */
    fun of(profile: BackupProfile): String = buildString {
        append(profile.sourceKind.name)
        append('|')
        append(
            when (profile.sourceKind) {
                SourceKind.ALBUM -> profile.albumId.toString()
                SourceKind.FOLDER -> profile.sourceTreeUri
            }
        )
        append('|')
        append(profile.remoteDir.trim('/'))
        append('|')
        append(profile.layout.name)
    }

    /** @param stored 清单文件里记录的签名；null/空白表示老版本清单。 */
    fun needsReset(stored: String?, current: String): Boolean =
        !stored.isNullOrBlank() && stored != current

    /**
     * 执行期间是否改过「会影响本轮结果」的字段。
     *
     * 自动备份/打开 App 自动执行这类开关**不算**：它们只决定下次要不要跑，
     * 不改变本次正在做的事，把它们算进来只会让日志里冒出无意义的"配置已修改"。
     */
    fun executionChanged(before: BackupProfile, after: BackupProfile): Boolean =
        of(before) != of(after) ||
            before.name != after.name ||
            before.includeVideos != after.includeVideos ||
            before.conflict != after.conflict ||
            before.maxPerRun != after.maxPerRun ||
            before.retryCount != after.retryCount ||
            before.dedup != after.dedup ||
            before.dedupRecycle != after.dedupRecycle
}
