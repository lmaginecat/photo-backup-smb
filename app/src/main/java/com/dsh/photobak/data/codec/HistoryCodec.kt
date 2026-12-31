package com.dsh.photobak.data.codec

import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.storage.Codec
import org.json.JSONArray
import org.json.JSONObject

/**
 * `history.json` 的整文档编解码：`{ version: 1, records: [...] }`。
 *
 * 字段兜底对齐 v1.7.1：缺省数值为 0、未知状态回落 `FAILED`、`fullScan` 缺省 false。
 * 120 天保留策略不在这里做（仓库层 `HistoryStore` 读写时裁剪）。
 */
object HistoryCodec : Codec<List<BackupRecord>> {

    override fun decode(root: JSONObject): List<BackupRecord> {
        val array = root.optJSONArray("records") ?: JSONArray()
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { decodeRecord(it) }
        }
    }

    override fun encode(value: List<BackupRecord>): JSONObject {
        val array = JSONArray()
        value.forEach { array.put(encodeRecord(it)) }
        return JSONObject().put("version", 1).put("records", array)
    }

    fun decodeRecord(o: JSONObject): BackupRecord = BackupRecord(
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

    fun encodeRecord(r: BackupRecord): JSONObject = JSONObject()
        .put("id", r.id)
        .put("profileId", r.profileId)
        .put("profileName", r.profileName)
        .put("sourceLabel", r.sourceLabel)
        .put("targetPath", r.targetPath)
        .put("trigger", r.trigger)
        .put("startedAt", r.startedAt)
        .put("finishedAt", r.finishedAt)
        .put("status", r.status.name)
        .put("uploaded", r.uploaded)
        .put("failed", r.failed)
        .put("skipped", r.skipped)
        .put("deduped", r.deduped)
        .put("remaining", r.remaining)
        .put("scanned", r.scanned)
        .put("bytes", r.bytes)
        .put("fullScan", r.fullScan)
        .put("message", r.message)
}
