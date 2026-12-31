package com.dsh.photobak.data.codec

import com.dsh.photobak.data.FileAction
import com.dsh.photobak.testutil.Golden
import com.dsh.photobak.testutil.JsonAssert
import com.dsh.photobak.testutil.LegacyV171
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** file-log.json 的 v1.7.1 golden 样本：动作枚举、缺省值与往返。 */
class FileLogCodecGoldenTest {

    private val fixture = Golden.json("file-log.json")
    private val decoded = FileLogCodec.decode(fixture)

    @Test
    fun `golden 六条明细逐字段解码 全部动作与未知动作兜底`() {
        assertEquals(6, decoded.size)
        assertEquals(
            listOf(
                FileAction.UPLOADED,
                FileAction.SKIPPED,
                FileAction.FAILED,
                FileAction.DEDUP,
                FileAction.DEFERRED,
                FileAction.FAILED, // 未知动作回落 FAILED
            ),
            decoded.map { it.action },
        )

        val first = decoded[0]
        assertEquals("b-1", first.batchId)
        assertEquals("IMG_0001.jpg", first.name)
        assertEquals("PhotoBackup/Camera/IMG_0001.jpg", first.remotePath)
        assertEquals(3145728L, first.size)
        assertEquals(1766800001000L, first.at)
        assertEquals("", first.message)

        val deferred = decoded[4]
        assertEquals(FileAction.DEFERRED, deferred.action)
        assertEquals("远端空间不足", deferred.message)

        val unknown = decoded[5]
        assertEquals("b-orphan", unknown.batchId)
        assertEquals(FileAction.FAILED, unknown.action)
        assertEquals("未知动作", unknown.message)
    }

    @Test
    fun `编码输出为 version 1 的 entries 根结构且字段名与旧版一致`() {
        val root = FileLogCodec.encode(decoded)
        assertEquals(1, root.getInt("version"))
        assertFalse(root.has("schemaVersion"))
        val array = root.getJSONArray("entries")
        assertEquals(6, array.length())
        assertEquals(
            setOf("batchId", "profileId", "name", "remotePath", "size", "action", "message", "at"),
            array.getJSONObject(0).keys().asSequence().toSet(),
        )

        val again = FileLogCodec.encode(FileLogCodec.decode(root))
        JsonAssert.assertJsonEquals(root, again)
    }

    @Test
    fun `v1_7_1 旧解析器能读回 v2 写出的文件得到相同明细`() {
        val written = FileLogCodec.encode(decoded)
        assertEquals(decoded, LegacyV171.fileLogs(written))
    }

    @Test
    fun `缺省字段按空串与零兜底 缺 entries 视为空列表`() {
        val sparse = FileLogCodec.decodeEntry(JSONObject().put("action", "UPLOADED"))
        assertEquals("", sparse.batchId)
        assertEquals(0L, sparse.size)
        assertEquals(0L, sparse.at)
        assertTrue(FileLogCodec.decode(JSONObject()).isEmpty())
        assertTrue(FileLogCodec.decode(JSONObject().put("entries", JSONArray().put("x"))).isEmpty())
    }
}
