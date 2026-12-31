package com.dsh.photobak.data.codec

import com.dsh.photobak.data.storage.Codec
import com.dsh.photobak.util.DedupLedger
import org.json.JSONArray
import org.json.JSONObject

/**
 * `dedup-ledger.json` 的整文档编解码：`{ version: 1, entries: [...] }`。
 *
 * 与 v1.7.1 的 `DedupStore` 内联逻辑一致：路径去首尾空白并去掉一层 `/`，
 * 被删路径或保留路径为空的条目直接丢弃（历史脏数据容错）。
 */
object DedupLedgerCodec : Codec<List<DedupLedger.Entry>> {

    override fun decode(root: JSONObject): List<DedupLedger.Entry> {
        val array = root.optJSONArray("entries") ?: JSONArray()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val deleted = item.optString("deletedPath").trim().trim('/')
            val keeper = item.optString("keeperPath").trim().trim('/')
            if (deleted.isBlank() || keeper.isBlank()) return@mapNotNull null
            DedupLedger.Entry(
                deletedPath = deleted,
                keeperPath = keeper,
                size = item.optLong("size", 0L),
                at = item.optLong("at", 0L),
            )
        }
    }

    override fun encode(value: List<DedupLedger.Entry>): JSONObject {
        val array = JSONArray()
        value.forEach { entry ->
            array.put(
                JSONObject()
                    .put("deletedPath", entry.deletedPath)
                    .put("keeperPath", entry.keeperPath)
                    .put("size", entry.size)
                    .put("at", entry.at)
            )
        }
        return JSONObject().put("version", 1).put("entries", array)
    }
}
