package com.dsh.photobak.data.codec

import com.dsh.photobak.testutil.Golden
import com.dsh.photobak.testutil.LegacyV171
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** backup-index 的 v1.7.1 golden 样本：v1/v2 双格式读取与升级写回。 */
class IndexCodecGoldenTest {

    @Test
    fun `v1 golden 索引读出不丢条目并标记旧格式`() {
        val root = Golden.json("backup-index-v1.json")
        val document = IndexCodec.decode(root)
        assertTrue(document.legacy)
        assertEquals("ALBUM|-1234567890|PhotoBackup/Camera|YEAR_MONTH", document.scope)
        assertEquals(2, document.entries.size)
        assertTrue(document.entries.values.all { it.isEmpty() })
        assertTrue(document.entries.containsKey("album|-1234567890|1001|IMG_0001.jpg|3145728|1766800000000"))

        // 与旧解析器一致
        val legacy = LegacyV171.index(root)
        assertEquals(legacy.entries, document.entries)
        assertEquals(legacy.scope, document.scope)
        assertTrue(legacy.legacy)
    }

    @Test
    fun `v1 索引写回升级为 version 2 且 keys 兼容旧读端`() {
        val document = IndexCodec.decode(Golden.json("backup-index-v1.json"))
        val upgraded = IndexCodec.encode(document)
        assertEquals(2, upgraded.getInt("version"))
        assertFalse(upgraded.has("schemaVersion")) // schemaVersion 由 JsonStore 写入
        val keys = upgraded.getJSONArray("keys")
        assertEquals(2, keys.length())
        assertEquals(0, upgraded.getJSONObject("hashes").length())

        val reread = IndexCodec.decode(upgraded)
        assertFalse(reread.legacy)
        assertEquals(document.entries, reread.entries)
        assertEquals(document.scope, reread.scope)
    }

    @Test
    fun `v2 golden 索引逐字段解码`() {
        val root = Golden.json("backup-index-v2.json")
        val document = IndexCodec.decode(root)
        assertFalse(document.legacy)
        assertEquals("ALBUM|-1234567890|PhotoBackup/Camera|YEAR_MONTH", document.scope)
        assertEquals(
            mapOf(
                "k1" to "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                "k2" to "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
                "k3" to "",
            ),
            document.entries,
        )
        // 与旧解析器一致
        val legacy = LegacyV171.index(root)
        assertEquals(legacy.entries, document.entries)
        assertFalse(legacy.legacy)
    }

    @Test
    fun `v2 索引往返稳定且只把非空哈希写进 hashes`() {
        val document = IndexCodec.decode(Golden.json("backup-index-v2.json"))
        val encoded = IndexCodec.encode(document)
        assertEquals(2, encoded.getInt("version"))
        assertEquals(3, encoded.getJSONArray("keys").length())
        val hashes = encoded.getJSONObject("hashes")
        assertEquals(setOf("k1", "k2"), hashes.keys().asSequence().toSet())

        val again = IndexCodec.encode(IndexCodec.decode(encoded))
        assertEquals(encoded.toString(), again.toString())
    }

    @Test
    fun `旧解析器能读回 v2 写出的索引得到相同条目`() {
        val written = IndexCodec.encode(IndexCodec.decode(Golden.json("backup-index-v2.json")))
        val legacy = LegacyV171.index(written)
        val document = IndexCodec.decode(written)
        assertEquals(document.entries, legacy.entries)
        assertEquals(document.scope, legacy.scope)
        assertFalse(legacy.legacy)
    }

    @Test
    fun `根对象带 schemaVersion 不影响索引版本判断`() {
        val root = Golden.json("backup-index-v1.json").put("schemaVersion", 1)
        val document = IndexCodec.decode(root)
        assertTrue(document.legacy) // legacy 只看 version 字段
        assertEquals(2, document.entries.size)
    }

    @Test
    fun `空根对象视为空索引`() {
        val document = IndexCodec.decode(JSONObject())
        assertTrue(document.legacy)
        assertEquals("", document.scope)
        assertTrue(document.entries.isEmpty())
    }
}
