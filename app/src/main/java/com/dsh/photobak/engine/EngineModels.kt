package com.dsh.photobak.engine

import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.domain.path.RemotePath
import java.util.Locale

/**
 * 引擎层的源文件视图：与 Android 的 [com.dsh.photobak.data.SourceFile] 字段一一对应，
 * 但 `uri` 只保留字符串形式，使 engine 包可以完全脱离 Android 类型在 JVM 单测里驱动。
 *
 * `indexKey` 的口径必须与 v1.7.1 完全一致：`"$uri:$size:$lastModified"`，
 * 否则覆盖升级后旧索引里的键全部对不上，会触发一次全量重传。
 */
data class EngineFile(
    val uri: String,
    val displayName: String,
    val size: Long,
    val lastModified: Long,
    val relativePath: String = "",
    val isVideo: Boolean = false,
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

/** 上传进度快照（对应 v1 的 `BackupEngine.Progress`，文案拼装口径保持一致）。 */
data class EngineProgress(
    val done: Int,
    val total: Int,
    val name: String,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
) {
    fun text(): String = buildString {
        append(done)
        append('/')
        append(total)
        if (bytesTotal > 0L) {
            append(" · ")
            append(bytesDone * 100 / bytesTotal)
            append("%")
        }
        append("：")
        append(name)
    }
}

/** 一次执行的结论（对应 v1 的 `BackupEngine.Outcome`）。 */
data class EngineOutcome(
    val ok: Boolean,
    val message: String,
    val uploaded: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
    val remaining: Int = 0,
    val status: BackupStatus = BackupStatus.SUCCESS,
    /** 本轮被手动停止/暂停中止；服务层不应自动续传下一批。 */
    val aborted: Boolean = false,
    /** 因远端空间不足留待下次的项数；非 0 时不自动续传（空间不会马上变多）。 */
    val deferred: Int = 0,
)

/** 单个上传任务的结果（并行/串行共用）。 */
internal class UploadTaskResult(
    val file: EngineFile,
    val outcome: com.dsh.photobak.smb.UploadResult?,
    val error: Throwable?,
)

/**
 * 本轮执行被手动停止 / 暂停期间服务被关闭。
 * 沿上传 → 重试 → 引擎收尾链向上抛；重试逻辑不会把它当网络错误重试。
 */
class RunAbortedException : RuntimeException("已暂停的备份被中止")
