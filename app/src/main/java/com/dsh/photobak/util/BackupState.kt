package com.dsh.photobak.util

import com.dsh.photobak.backup.RunStatus
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus

/**
 * 历史记录的展示辅助。
 *
 * 一个真实场景：备份跑到一半进程被系统杀掉（或者用户重装 APK），
 * 那条 RUNNING 记录就永远停在"进行中"。界面不能一直这么显示，
 * 超过阈值就按"已中断"呈现——只改展示，不动数据，避免误判正在跑的任务。
 *
 * 判断"是不是真的在跑"不能只看时间：531 MB 的视频能传两分钟，任何固定超时
 * 都可能把活人误判成死者。所以以 [RunStatus] 的实时状态为准：正在跑的那份
 * 配置天然是"备份中"，其余挂在 RUNNING 上的记录才是残留。
 */
object BackupState {

    /** 超过这个时长仍未结束，就认为那次执行的进程已经没了。 */
    const val STALE_MS = 30 * 60 * 1000L

    /**
     * 当前没有任何任务在跑时，一条 RUNNING 记录撑过这个时长就判定为残留。
     * 留出几秒余量，避免"上一个任务刚结束、下一批还没起来"的间隙误判。
     */
    const val IDLE_GRACE_MS = 30_000L

    /**
     * @param liveProfileId 当前正在执行的配置 id；默认取 [RunStatus]。
     *   单测里显式传入，避免依赖全局状态。
     */
    fun isInterrupted(
        record: BackupRecord,
        now: Long = System.currentTimeMillis(),
        liveProfileId: String? = RunStatus.live.value?.profileId,
    ): Boolean {
        if (record.status != BackupStatus.RUNNING) return false
        if (record.profileId == liveProfileId) return false
        if (now - record.startedAt > STALE_MS) return true
        // 既不是当前在跑的那份配置，又撑过宽限期：只可能是上一次进程留下的残留
        return now - record.startedAt > IDLE_GRACE_MS
    }

    fun label(
        record: BackupRecord?,
        now: Long = System.currentTimeMillis(),
        liveProfileId: String? = RunStatus.live.value?.profileId,
    ): String = when {
        record == null -> "未执行"
        isInterrupted(record, now, liveProfileId) -> "已中断"
        record.status == BackupStatus.RUNNING -> "备份中"
        record.status == BackupStatus.FAILED -> "异常"
        else -> "空闲"
    }
}
