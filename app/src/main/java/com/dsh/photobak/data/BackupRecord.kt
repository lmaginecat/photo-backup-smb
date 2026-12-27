package com.dsh.photobak.data

import org.json.JSONObject

enum class BackupStatus(val label: String) {
    RUNNING("进行中"),
    SUCCESS("成功"),
    PARTIAL("部分失败"),
    FAILED("失败"),
    SKIPPED("已跳过");

    companion object {
        fun fromName(value: String): BackupStatus =
            values().firstOrNull { it.name == value } ?: FAILED
    }
}

/**
 * 一次备份执行的记录。开始执行时以 RUNNING 落盘，结束后原地更新，
 * 这样执行过程中打开记录页也能看到"进行中"。
 */
data class BackupRecord(
    val id: String,
    val profileId: String,
    val profileName: String,
    val sourceLabel: String,
    val targetPath: String,
    val trigger: String,
    val startedAt: Long,
    val finishedAt: Long = 0L,
    val status: BackupStatus = BackupStatus.RUNNING,
    val uploaded: Int = 0,
    val failed: Int = 0,
    /** 远端已有同名文件、按策略跳过而未上传的数量。 */
    val skipped: Int = 0,
    /** 跨目录去重时删除的重复副本数量。 */
    val deduped: Int = 0,
    val remaining: Int = 0,
    /** 本轮扫描到的待评估文件总数（含已备份过的）。 */
    val scanned: Int = 0,
    /** 本批次写入的字节数，用于记录页显示流量。 */
    val bytes: Long = 0L,
    /** 是否「上传全部文件」（忽略增量索引）。 */
    val fullScan: Boolean = false,
    val message: String = "",
) {
    val durationMs: Long
        get() = if (finishedAt > startedAt) finishedAt - startedAt else 0L

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("profileId", profileId)
        .put("profileName", profileName)
        .put("sourceLabel", sourceLabel)
        .put("targetPath", targetPath)
        .put("trigger", trigger)
        .put("startedAt", startedAt)
        .put("finishedAt", finishedAt)
        .put("status", status.name)
        .put("uploaded", uploaded)
        .put("failed", failed)
        .put("skipped", skipped)
        .put("deduped", deduped)
        .put("remaining", remaining)
        .put("scanned", scanned)
        .put("bytes", bytes)
        .put("fullScan", fullScan)
        .put("message", message)

    companion object {
        fun fromJson(o: JSONObject): BackupRecord = BackupRecord(
            id = o.optString("id"),
            profileId = o.optString("profileId"),
            profileName = o.optString("profileName"),
            sourceLabel = o.optString("sourceLabel"),
            targetPath = o.optString("targetPath"),
            trigger = o.optString("trigger"),
            startedAt = o.optLong("startedAt"),
            finishedAt = o.optLong("finishedAt"),
            status = BackupStatus.fromName(o.optString("status")),
            uploaded = o.optInt("uploaded"),
            failed = o.optInt("failed"),
            skipped = o.optInt("skipped"),
            deduped = o.optInt("deduped"),
            remaining = o.optInt("remaining"),
            scanned = o.optInt("scanned"),
            bytes = o.optLong("bytes"),
            fullScan = o.optBoolean("fullScan", false),
            message = o.optString("message"),
        )
    }
}
