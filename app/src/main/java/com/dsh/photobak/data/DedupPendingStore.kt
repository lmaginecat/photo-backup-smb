package com.dsh.photobak.data

import android.content.Context
import com.dsh.photobak.data.codec.DedupPendingCodec
import com.dsh.photobak.util.DedupPending
import com.dsh.photobak.util.LogBus
import com.dsh.photobak.util.RecycleBin

/**
 * 去重安全闸的持久化：待确认的清理计划 + 用户确认凭据。
 *
 * 确认凭据带 10 分钟有效期并记录确认时的计划删除数：确认后只放行「删除数不超过
 * 当时展示数量」的那一轮；期间计划变大（比如又传了新副本）会再次拦截确认，避免
 * 用户在不知情的情况下删掉更多文件。
 */
class DedupPendingStore(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): DedupPending? {
        val text = sp.getString(K_PENDING, null) ?: return null
        return DedupPendingCodec.parse(text)
    }

    fun save(pending: DedupPending) {
        sp.edit()
            .putString(K_PENDING, DedupPendingCodec.encodeToString(pending))
            // 新的待确认计划覆盖旧确认
            .remove(K_APPROVED_PROFILE)
            .remove(K_APPROVED_COUNT)
            .remove(K_APPROVED_AT)
            .apply()
    }

    /** 用户点了「暂不清理」或任务已删除：清掉挂起的计划。 */
    fun clearPending() {
        sp.edit().remove(K_PENDING).apply()
    }

    fun approve(profileId: String, count: Int, now: Long = System.currentTimeMillis()) {
        sp.edit()
            .remove(K_PENDING)
            .putString(K_APPROVED_PROFILE, profileId)
            .putInt(K_APPROVED_COUNT, count)
            .putLong(K_APPROVED_AT, now)
            .apply()
    }

    /**
     * 消费一次用户确认：任务匹配、未超有效期且本轮删除数不超过确认时的数量才放行。
     * 无论是否放行，过期/不匹配的旧凭据都会清掉。
     */
    fun consumeApproval(profileId: String, count: Int, now: Long = System.currentTimeMillis()): Boolean {
        val approvedProfile = sp.getString(K_APPROVED_PROFILE, "") ?: ""
        val approvedCount = sp.getInt(K_APPROVED_COUNT, 0)
        val approvedAt = sp.getLong(K_APPROVED_AT, 0L)
        if (approvedProfile.isEmpty()) return false

        val fresh = now - approvedAt in 0..APPROVAL_TTL_MS
        val allowed = approvedProfile == profileId && fresh && approvedCount >= count
        if (!fresh || approvedProfile == profileId) {
            sp.edit()
                .remove(K_APPROVED_PROFILE)
                .remove(K_APPROVED_COUNT)
                .remove(K_APPROVED_AT)
                .apply()
        }
        return allowed
    }

    /** 首页弹窗：若挂起的任务已经不存在，清掉并返回 null 避免死循环提示。 */
    fun loadValid(profiles: List<BackupProfile>): DedupPending? {
        val pending = load() ?: return null
        if (profiles.none { it.id == pending.profileId }) {
            LogBus.log("去重待确认任务已不存在（${pending.profileName}），已清除提示")
            clearPending()
            return null
        }
        return pending
    }

    /**
     * 首页确认弹窗的正文：说清楚删多少、保留哪份、是否进回收站。
     */
    fun describe(pending: DedupPending, recycle: Boolean): String = buildString {
        append("任务「").append(pending.profileName.ifBlank { "未命名任务" }).append("」")
        append("本轮去重计划清理 ").append(pending.deleteCount).append(" 项重复副本")
        if (pending.groups > 0) append("（").append(pending.groups).append(" 组）")
        append("，达到安全阈值，已暂停执行，等待你确认。\n\n")
        append("处理方式：")
        append(
            if (recycle) {
                "移入共享根目录 ${RecycleBin.ROOT}/ 下，保留 ${RecycleBin.KEEP_DAYS} 天，到期自动清理；期间可手动移回。"
            } else {
                "本任务已关闭回收站，将从远端永久删除（不可恢复）。"
            }
        )
        if (pending.samplePaths.isNotEmpty()) {
            append("\n\n待清理示例：\n")
            pending.samplePaths.take(5).forEach { append("· ").append(it).append('\n') }
            if (pending.deleteCount > pending.samplePaths.size) append("… 其余 ").append(pending.deleteCount - pending.samplePaths.size).append(" 项")
        }
        append("\n\n确认后立即开始清理；选择「暂不清理」则本轮不删除任何文件。")
    }

    private companion object {
        const val PREFS_NAME = "dedup_pending"
        const val K_PENDING = "pending"
        const val K_APPROVED_PROFILE = "approved_profile"
        const val K_APPROVED_COUNT = "approved_count"
        const val K_APPROVED_AT = "approved_at"
        const val APPROVAL_TTL_MS = 10 * 60 * 1000L
    }
}
