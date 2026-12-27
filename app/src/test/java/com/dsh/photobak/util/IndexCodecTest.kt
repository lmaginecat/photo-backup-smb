package com.dsh.photobak.util

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 增量索引 JSON 格式：v1 兼容读取与 v2 哈希往返。 */
class IndexCodecTest {

    @Test
    fun `v1 旧索引只含 keys 时读出不丢条目且标记为旧格式`() {
        val text = JSONObject()
            .put("version", 1)
            .put("scope", "ALBUM|1|dir|FLAT")
            .put("keys", org.json.JSONArray(listOf("k1", "k2")))
            .toString()
        val decoded = IndexCodec.decode(text)
        assertTrue(decoded.legacy)
        assertEquals("ALBUM|1|dir|FLAT", decoded.scope)
        assertEquals(mapOf("k1" to "", "k2" to ""), decoded.entries)
    }

    @Test
    fun `v2 写入哈希后往返一致且不再是旧格式`() {
        val entries = linkedMapOf("k1" to "abcd", "k2" to "")
        val text = IndexCodec.encode("scope", entries)
        val root = JSONObject(text)
        assertEquals(2, root.getInt("version"))
        // 兼容旧读端：keys 数组仍包含全部键
        assertEquals(2, root.getJSONArray("keys").length())

        val decoded = IndexCodec.decode(text)
        assertFalse(decoded.legacy)
        assertEquals("abcd", decoded.entries["k1"])
        assertEquals("", decoded.entries["k2"])
    }

    @Test
    fun `仅有哈希的条目也会被恢复`() {
        val text = JSONObject()
            .put("version", 2)
            .put("keys", org.json.JSONArray(listOf("k1")))
            .put("hashes", JSONObject().put("k1", "h1").put("k2", "h2"))
            .toString()
        val decoded = IndexCodec.decode(text)
        assertEquals("h1", decoded.entries["k1"])
        assertEquals("h2", decoded.entries["k2"])
    }
}
