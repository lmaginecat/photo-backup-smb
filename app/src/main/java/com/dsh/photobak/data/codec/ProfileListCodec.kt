package com.dsh.photobak.data.codec

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.storage.Codec
import com.dsh.photobak.domain.model.ConflictPolicy
import com.dsh.photobak.domain.model.Layout
import com.dsh.photobak.domain.model.SourceKind
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * `profiles.json` 的整文档编解码：`{ version: 1, profiles: [...] }`。
 *
 * 旧数据兜底逐条对齐 v1.7.1 的 `BackupProfile.fromJson`：缺 `sourceKind` 由 `albumId`
 * 推导、缺 `id` 生成 UUID、越界数值钳制、未知枚举回落默认值、`wifiSsid` 去首尾空白。
 */
object ProfileListCodec : Codec<List<BackupProfile>> {

    override fun decode(root: JSONObject): List<BackupProfile> {
        val array = root.optJSONArray("profiles") ?: JSONArray()
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { decodeProfile(it) }
        }
    }

    override fun encode(value: List<BackupProfile>): JSONObject {
        val array = JSONArray()
        value.forEach { array.put(encodeProfile(it)) }
        return JSONObject().put("version", 1).put("profiles", array)
    }

    /** 单条配置解码（供测试与仓库复用）。 */
    fun decodeProfile(o: JSONObject): BackupProfile {
        val albumId = o.optLong("albumId", 0L)
        // 老数据没有 sourceKind：有 albumId 视为相册，否则一律目录源
        val kind = SourceKind.fromName(o.optString("sourceKind"))
            ?: if (albumId != 0L) SourceKind.ALBUM else SourceKind.FOLDER

        return BackupProfile(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = o.optString("name"),
            sourceKind = kind,
            sourceTreeUri = o.optString("sourceTreeUri"),
            albumId = albumId,
            albumName = o.optString("albumName"),
            sourceLabel = o.optString("sourceLabel"),
            remoteDir = o.optString("remoteDir"),
            includeVideos = o.optBoolean("includeVideos", false),
            wifiOnly = o.optBoolean("wifiOnly", true),
            chargingOnly = o.optBoolean("chargingOnly", false),
            autoEnabled = o.optBoolean("autoEnabled", false),
            autoOnOpen = o.optBoolean("autoOnOpen", false),
            maxPerRun = o.optInt("maxPerRun", 300),
            retryCount = o.optInt("retryCount", 2).coerceIn(0, 5),
            layout = Layout.fromName(o.optString("layout")) ?: Layout.FLAT,
            conflict = ConflictPolicy.fromName(o.optString("conflict")) ?: ConflictPolicy.SKIP,
            dedup = o.optBoolean("dedup", false),
            dedupRecycle = o.optBoolean("dedupRecycle", true),
            parallelUpload = o.optBoolean("parallelUpload", true),
            wifiSsid = o.optString("wifiSsid").trim(),
            scheduleEnabled = o.optBoolean("scheduleEnabled", false),
            scheduleDays = o.optString("scheduleDays", "1,2,3,4,5,6,7"),
            scheduleStartMinute = o.optInt("scheduleStartMinute", 120).coerceIn(0, 24 * 60 - 1),
            scheduleWindowHours = o.optInt("scheduleWindowHours", 2).coerceIn(1, 6),
        )
    }

    /** 单条配置编码（26 个字段，字段名与 v1.7.1 完全一致）。 */
    fun encodeProfile(p: BackupProfile): JSONObject = JSONObject()
        .put("id", p.id)
        .put("name", p.name)
        .put("sourceKind", p.sourceKind.name)
        .put("sourceTreeUri", p.sourceTreeUri)
        .put("albumId", p.albumId)
        .put("albumName", p.albumName)
        .put("sourceLabel", p.sourceLabel)
        .put("remoteDir", p.remoteDir)
        .put("includeVideos", p.includeVideos)
        .put("wifiOnly", p.wifiOnly)
        .put("chargingOnly", p.chargingOnly)
        .put("autoEnabled", p.autoEnabled)
        .put("autoOnOpen", p.autoOnOpen)
        .put("maxPerRun", p.maxPerRun)
        .put("retryCount", p.retryCount)
        .put("layout", p.layout.name)
        .put("conflict", p.conflict.name)
        .put("dedup", p.dedup)
        .put("dedupRecycle", p.dedupRecycle)
        .put("parallelUpload", p.parallelUpload)
        .put("wifiSsid", p.wifiSsid)
        .put("scheduleEnabled", p.scheduleEnabled)
        .put("scheduleDays", p.scheduleDays)
        .put("scheduleStartMinute", p.scheduleStartMinute)
        .put("scheduleWindowHours", p.scheduleWindowHours)
}
