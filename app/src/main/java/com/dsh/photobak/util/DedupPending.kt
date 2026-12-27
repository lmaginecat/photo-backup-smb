package com.dsh.photobak.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * 被去重安全闸拦下、等待用户确认的一轮清理。持久化在 SharedPreferences 里，
 * 进程被杀/重启后首页仍能弹出确认，而不是让用户永远等不到解释。
 */
data class DedupPending(
    val profileId: String,
    val profileName: String,
    val share: String,
    val remoteDir: String,
    val deleteCount: Int,
    val groups: Int,
    /** 前几条待删路径，让用户在确认前能看清到底要删什么。 */
    val samplePaths: List<String>,
    val createdAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("profileId", profileId)
        .put("profileName", profileName)
        .put("share", share)
        .put("remoteDir", remoteDir)
        .put("deleteCount", deleteCount)
        .put("groups", groups)
        .put("samplePaths", JSONArray(samplePaths))
        .put("createdAt", createdAt)

    companion object {
        fun fromJson(o: JSONObject): DedupPending? {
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

        fun parse(text: String): DedupPending? = runCatching {
            fromJson(JSONObject(text))
        }.getOrNull()
    }
}
