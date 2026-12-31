package com.dsh.photobak.data.codec

import com.dsh.photobak.util.DedupPending
import org.json.JSONArray
import org.json.JSONObject

/**
 * 待确认去重计划的编解码（存 SharedPreferences 字符串，不走 JsonStore）。
 *
 * 容错语义与 v1.7.1 的 `DedupPending.parse/fromJson` 一致：非法 JSON、缺 `profileId`、
 * `deleteCount <= 0` 都视为「无挂起计划」返回 null；示例路径里的空值被过滤。
 */
object DedupPendingCodec {

    fun encode(pending: DedupPending): JSONObject = JSONObject()
        .put("profileId", pending.profileId)
        .put("profileName", pending.profileName)
        .put("share", pending.share)
        .put("remoteDir", pending.remoteDir)
        .put("deleteCount", pending.deleteCount)
        .put("groups", pending.groups)
        .put("samplePaths", JSONArray(pending.samplePaths))
        .put("createdAt", pending.createdAt)

    fun decode(o: JSONObject): DedupPending? {
        val profileId = o.optString("profileId").trim()
        if (profileId.isEmpty()) return null
        val count = o.optInt("deleteCount", 0)
        if (count <= 0) return null
        val array = o.optJSONArray("samplePaths") ?: JSONArray()
        val samples = (0 until array.length()).mapNotNull { index ->
            array.optString(index).takeIf { it.isNotBlank() }
        }
        return DedupPending(
            profileId = profileId,
            profileName = o.optString("profileName"),
            share = o.optString("share"),
            remoteDir = o.optString("remoteDir"),
            deleteCount = count,
            groups = o.optInt("groups", 0),
            samplePaths = samples,
            createdAt = o.optLong("createdAt", 0L),
        )
    }

    /** 非法 JSON / 关键字段缺失都返回 null（坏数据视为无挂起计划）。 */
    fun parse(text: String): DedupPending? = runCatching {
        decode(JSONObject(text))
    }.getOrNull()

    fun encodeToString(pending: DedupPending): String = encode(pending).toString()
}
