package com.dsh.photobak.data.codec

import com.dsh.photobak.testutil.Golden
import com.dsh.photobak.testutil.JsonAssert
import com.dsh.photobak.testutil.LegacyV171
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** dedup-ledger.json 的 v1.7.1 golden 样本：脏条目丢弃、路径清洗与往返。 */
class DedupLedgerCodecGoldenTest {

    private val fixture = Golden.json("dedup-ledger.json")
    private val decoded = DedupLedgerCodec.decode(fixture)

    @Test
    fun `golden 五条里非法路径被丢弃 合法条目按旧规则清洗`() {
        assertEquals(3, decoded.size)

        val first = decoded[0]
        assertEquals("PhotoBackup/Old/IMG_0001.jpg", first.deletedPath)
        assertEquals("PhotoBackup/Camera/IMG_0001.jpg", first.keeperPath)
        assertEquals(3145728L, first.size)
        assertEquals(1766800000000L, first.at)

        // 去首尾空白 + 去一层 '/'；反斜杠不在旧规则清洗范围内，保持原样
        val second = decoded[1]
        assertEquals("PhotoBackup/Backup2/IMG_0002.jpg", second.deletedPath)
        assertEquals("\\PhotoBackup\\Camera\\IMG_0002.jpg", second.keeperPath)

        // 缺 size/at 按 0 兜底
        val third = decoded[2]
        assertEquals("PhotoBackup/A/z.jpg", third.deletedPath)
        assertEquals("PhotoBackup/B/z.jpg", third.keeperPath)
        assertEquals(0L, third.size)
        assertEquals(0L, third.at)
    }

    @Test
    fun `编码输出为 version 1 的 entries 根结构且往返稳定`() {
        val root = DedupLedgerCodec.encode(decoded)
        assertEquals(1, root.getInt("version"))
        assertFalse(root.has("schemaVersion"))
        val array = root.getJSONArray("entries")
        assertEquals(3, array.length())
        assertEquals(
            setOf("deletedPath", "keeperPath", "size", "at"),
            array.getJSONObject(0).keys().asSequence().toSet(),
        )
        val again = DedupLedgerCodec.encode(DedupLedgerCodec.decode(root))
        JsonAssert.assertJsonEquals(root, again)
    }

    @Test
    fun `v1_7_1 旧解析器能读回 v2 写出的文件得到相同条目`() {
        val written = DedupLedgerCodec.encode(decoded)
        assertEquals(decoded, LegacyV171.dedupEntries(written))
    }

    @Test
    fun `脏 fixture 经旧新解析器读出一致`() {
        assertEquals(decoded, LegacyV171.dedupEntries(fixture))
    }

    @Test
    fun `空根对象与空 entries 视为空台账`() {
        assertTrue(DedupLedgerCodec.decode(JSONObject()).isEmpty())
        assertTrue(
            DedupLedgerCodec.decode(JSONObject().put("entries", JSONArray().put("x").put(JSONObject.NULL)))
                .isEmpty()
        )
    }
}
