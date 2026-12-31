package com.dsh.photobak.data.codec

import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.FileLog
import com.dsh.photobak.data.storage.Codec
import org.json.JSONArray
import org.json.JSONObject

/**
 * `file-log.json` 的整文档编解码：`{ version: 1, entries: [...] }`。
 *
 * 未知动作回落 `FAILED`（与 v1.7.1 的 `FileAction.fromName` 一致）；
 * 按批次保留/裁剪策略由仓库层 `FileLogStore` 负责，不在 codec 内。
 */
object FileLogCodec : Codec<List<FileLog>> {

    override fun decode(root: JSONObject): List<FileLog> {
        val array = root.optJSONArray("entries") ?: JSONArray()
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { decodeEntry(it) }
        }
    }

    override fun encode(value: List<FileLog>): JSONObject {
        val array = JSONArray()
        value.forEach { array.put(encodeEntry(it)) }
        return JSONObject().put("version", 1).put("entries", array)
    }

    fun decodeEntry(o: JSONObject): FileLog = FileLog(
        batchId = o.optString("batchId"),
        profileId = o.optString("profileId"),
        name = o.optString("name"),
        remotePath = o.optString("remotePath"),
        size = o.optLong("size"),
        action = FileAction.fromName(o.optString("action")),
        message = o.optString("message"),
        at = o.optLong("at"),
    )

    fun encodeEntry(e: FileLog): JSONObject = JSONObject()
        .put("batchId", e.batchId)
        .put("profileId", e.profileId)
        .put("name", e.name)
        .put("remotePath", e.remotePath)
        .put("size", e.size)
        .put("action", e.action.name)
        .put("message", e.message)
        .put("at", e.at)
}
