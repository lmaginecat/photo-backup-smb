package com.dsh.photobak.util

import com.dsh.photobak.data.codec.DedupPendingCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 待确认去重计划：JSON 往返与坏数据容错。 */
class DedupPendingTest {

    @Test
    fun `序列化往返保留全部字段`() {
        val pending = DedupPending(
            profileId = "p1",
            profileName = "相机",
            share = "sda2",
            remoteDir = "PhotoBackup/Camera",
            deleteCount = 120,
            groups = 100,
            samplePaths = listOf("PhotoBackup/Old/A.jpg", "PhotoBackup/Old/B.jpg"),
            createdAt = 1_700_000_000_000L,
        )
        val restored = DedupPendingCodec.parse(DedupPendingCodec.encodeToString(pending))
        assertEquals(pending, restored)
    }

    @Test
    fun `缺少关键字段或删除数为零时返回 null`() {
        assertNull(DedupPendingCodec.parse("{}"))
        assertNull(DedupPendingCodec.parse("""{"profileId":"p1","deleteCount":0}"""))
        assertNull(DedupPendingCodec.parse("not json"))
    }

    @Test
    fun `示例路径里的空值被过滤`() {
        val parsed = DedupPendingCodec.parse(
            """{"profileId":"p1","deleteCount":20,"groups":10,"samplePaths":["A.jpg","","  "],"createdAt":5}"""
        )!!
        assertEquals(listOf("A.jpg"), parsed.samplePaths)
        assertEquals(20, parsed.deleteCount)
        assertTrue(parsed.samplePaths.size == 1)
    }

    @Test
    fun `编码键集合与 v1_7_1 一致且能被旧解析器读回`() {
        val pending = DedupPending(
            profileId = "p1",
            profileName = "相机",
            share = "sda2",
            remoteDir = "PhotoBackup/Camera",
            deleteCount = 120,
            groups = 100,
            samplePaths = listOf("PhotoBackup/Old/A.jpg"),
            createdAt = 1_700_000_000_000L,
        )
        val encoded = DedupPendingCodec.encodeToString(pending)
        val root = org.json.JSONObject(encoded)
        assertEquals(
            setOf(
                "profileId", "profileName", "share", "remoteDir",
                "deleteCount", "groups", "samplePaths", "createdAt",
            ),
            root.keys().asSequence().toSet(),
        )
        assertEquals(pending, com.dsh.photobak.testutil.LegacyV171.dedupPending(encoded))
        assertEquals(pending, DedupPendingCodec.parse(encoded))
    }
}
