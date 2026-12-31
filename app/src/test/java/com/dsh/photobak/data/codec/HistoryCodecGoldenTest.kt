package com.dsh.photobak.data.codec

import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.testutil.Golden
import com.dsh.photobak.testutil.JsonAssert
import com.dsh.photobak.testutil.LegacyV171
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** history.json 的 v1.7.1 golden 样本：状态兜底、缺省值、往返稳定与旧解析器可回退。 */
class HistoryCodecGoldenTest {

    private val fixture = Golden.json("history.json")
    private val decoded = HistoryCodec.decode(fixture)

    @Test
    fun `golden 七条记录逐字段解码含状态与缺省值`() {
        assertEquals(7, decoded.size)
        assertEquals(
            listOf(
                BackupStatus.SUCCESS,
                BackupStatus.PARTIAL,
                BackupStatus.RUNNING,
                BackupStatus.FAILED,
                BackupStatus.SKIPPED,
                BackupStatus.FAILED, // 未知状态回落 FAILED
                BackupStatus.SUCCESS,
            ),
            decoded.map { it.status },
        )

        val ok = decoded[0]
        assertEquals("b-1", ok.id)
        assertEquals("手动", ok.trigger)
        assertEquals(1766800000000L, ok.startedAt)
        assertEquals(180000L, ok.durationMs)
        assertEquals(24, ok.uploaded)
        assertEquals(3, ok.skipped)
        assertEquals(1, ok.deduped)
        assertEquals(134637158L, ok.bytes)
        assertFalse(ok.fullScan)

        // 缺数字字段全部按 0 兜底，缺 fullScan 按 false
        val skipped = decoded[4]
        assertEquals("b-5", skipped.id)
        assertEquals("没有可备份的文件", skipped.message)
        assertEquals(1767050000500L, skipped.finishedAt)
        assertEquals(500L, skipped.durationMs)
        assertEquals(0, skipped.uploaded)
        assertEquals(0, skipped.failed)
        assertEquals(0L, skipped.bytes)
        assertFalse(skipped.fullScan)

        val weird = decoded[5]
        assertEquals(BackupStatus.FAILED, weird.status)
        assertEquals(1, weird.uploaded)
        assertEquals(1024L, weird.bytes)
        assertEquals("", weird.message)
    }

    @Test
    fun `编码输出为 version 1 的 records 根结构且往返稳定`() {
        val root = HistoryCodec.encode(decoded)
        assertEquals(1, root.getInt("version"))
        assertEquals(7, root.getJSONArray("records").length())
        assertFalse(root.has("schemaVersion"))

        val again = HistoryCodec.encode(HistoryCodec.decode(root))
        JsonAssert.assertJsonEquals(root, again)
    }

    @Test
    fun `规范首条记录往返语义等价`() {
        val single = JSONObject()
            .put("version", 1)
            .put("records", JSONArray(listOf(fixture.getJSONArray("records").getJSONObject(0))))
        val root = HistoryCodec.encode(HistoryCodec.decode(single))
        JsonAssert.assertJsonEquals(single, root)
    }

    @Test
    fun `v1_7_1 旧解析器能读回 v2 写出的文件得到相同记录`() {
        val written = HistoryCodec.encode(decoded)
        assertEquals(decoded, LegacyV171.records(written))
    }

    @Test
    fun `数组里的非对象元素被跳过 缺 records 视为空列表`() {
        val root = JSONObject().put("records", JSONArray().put(1).put(JSONObject.NULL))
        assertTrue(HistoryCodec.decode(root).isEmpty())
        assertTrue(HistoryCodec.decode(JSONObject()).isEmpty())
    }
}
