package com.dsh.photobak.data.codec

import com.dsh.photobak.data.storage.Codec
import org.json.JSONArray
import org.json.JSONObject

/**
 * 增量索引解码后的文档（原 `IndexCodec.Decoded`）。
 *
 * [legacy] 表示文件是旧格式（`version < 2`），调用方应尽快写回升级。
 */
data class IndexDocument(
    val scope: String,
    /** key -> sha256（无哈希时为空串） */
    val entries: Map<String, String>,
    val legacy: Boolean = false,
)

/**
 * 增量索引（`backup-index-*.json`）的整文档编解码（纯 JVM，原 `util/IndexCodec`）。
 *
 * v1：只有 `keys` 字符串数组（「这个文件传过了」）。
 * v2：在保留 `keys` 兼容旧读端的同时增加 `hashes`（key -> SHA-256），
 *     用于「校验备份」完整校验、重命名/换目录识别与哈希去重。
 *
 * 读旧文件时所有条目的哈希为空字符串，不会丢索引；写回时升为 `version=2`。
 * `schemaVersion` 不在 codec 里（由 `JsonStore` 统一写入/迁移），两者职责分离。
 */
object IndexCodec : Codec<IndexDocument> {

    override fun decode(root: JSONObject): IndexDocument {
        val entries = LinkedHashMap<String, String>()
        val keys = root.optJSONArray("keys") ?: JSONArray()
        for (i in 0 until keys.length()) {
            val key = keys.optString(i)
            if (key.isNotEmpty()) entries[key] = ""
        }
        val hashes = root.optJSONObject("hashes")
        if (hashes != null) {
            for (key in hashes.keys()) {
                val hash = hashes.optString(key).trim()
                if (hash.isEmpty()) continue
                // 即使旧 keys 里缺了这一条，有哈希也视为已备份
                entries[key] = hash
            }
        }
        return IndexDocument(
            scope = root.optString("scope"),
            entries = entries,
            legacy = root.optInt("version", 1) < 2,
        )
    }

    override fun encode(value: IndexDocument): JSONObject {
        val keys = JSONArray()
        val hashes = JSONObject()
        value.entries.forEach { (key, hash) ->
            keys.put(key)
            if (hash.isNotBlank()) hashes.put(key, hash)
        }
        return JSONObject()
            .put("version", 2)
            .put("scope", value.scope)
            .put("keys", keys)
            .put("hashes", hashes)
    }
}
