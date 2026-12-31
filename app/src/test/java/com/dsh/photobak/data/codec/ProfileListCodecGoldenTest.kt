package com.dsh.photobak.data.codec

import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.Layout
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.testutil.Golden
import com.dsh.photobak.testutil.JsonAssert
import com.dsh.photobak.testutil.LegacyV171
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** profiles.json 的 v1.7.1 golden 样本：兜底逻辑、往返稳定与旧解析器可回退。 */
class ProfileListCodecGoldenTest {

    private val fixture = Golden.json("profiles.json")
    private val decoded = ProfileListCodec.decode(fixture)

    @Test
    fun `golden 五条配置逐字段解码`() {
        assertEquals(5, decoded.size)

        val album = decoded[0]
        assertEquals("p-full-album", album.id)
        assertEquals("相机相册", album.name)
        assertEquals(SourceKind.ALBUM, album.sourceKind)
        assertEquals(-1234567890L, album.albumId)
        assertEquals("Camera", album.albumName)
        assertEquals("PhotoBackup/Camera", album.remoteDir)
        assertTrue(album.includeVideos)
        assertTrue(album.autoEnabled)
        assertEquals(Layout.YEAR_MONTH, album.layout)
        assertEquals(ConflictPolicy.RENAME, album.conflict)
        assertTrue(album.dedup)
        assertFalse(album.dedupRecycle)
        assertTrue(album.parallelUpload)
        assertEquals("HomeWiFi", album.wifiSsid)
        assertTrue(album.scheduleEnabled)
        assertEquals("1,3,5", album.scheduleDays)
        assertEquals(120, album.scheduleStartMinute)
        assertEquals(3, album.scheduleWindowHours)

        val folder = decoded[1]
        assertEquals(SourceKind.FOLDER, folder.sourceKind)
        assertEquals("content://tree/primary%3ADCIM", folder.sourceTreeUri)
        assertFalse(folder.wifiOnly)
        assertTrue(folder.chargingOnly)
        assertTrue(folder.autoOnOpen)
        assertEquals(500, folder.maxPerRun)
        assertEquals(0, folder.retryCount)
        assertFalse(folder.parallelUpload)
        assertEquals(1439, folder.scheduleStartMinute)
        assertEquals(1, folder.scheduleWindowHours)
    }

    @Test
    fun `老字段缺失与越界值按 v1_7_1 兜底`() {
        val legacy = decoded[2]
        assertEquals("p-legacy-album", legacy.id)
        assertEquals(SourceKind.ALBUM, legacy.sourceKind) // 无 sourceKind，由 albumId 推导
        assertEquals(99L, legacy.albumId)
        assertEquals(Layout.FLAT, legacy.layout)
        assertEquals(ConflictPolicy.SKIP, legacy.conflict)
        assertEquals(5, legacy.retryCount) // 99 钳到 5
        assertEquals(1439, legacy.scheduleStartMinute) // 5000 钳到 1439
        assertEquals(6, legacy.scheduleWindowHours) // 9 钳到 6
        assertTrue(legacy.dedupRecycle)
        assertTrue(legacy.parallelUpload)
        assertEquals("1,2,3,4,5,6,7", legacy.scheduleDays)
        assertEquals("", legacy.wifiSsid)

        val noId = decoded[3]
        assertTrue(noId.id.isNotBlank()) // 缺 id 生成 UUID
        assertEquals(SourceKind.FOLDER, noId.sourceKind)
        assertEquals(0, noId.retryCount) // -3 钳到 0
        assertEquals("OfficeWiFi", noId.wifiSsid) // 去首尾空白
        assertTrue(noId.isValid)

        val unknown = decoded[4]
        assertEquals(SourceKind.ALBUM, unknown.sourceKind) // 未知枚举 + albumId=7
        assertEquals(Layout.FLAT, unknown.layout)
        assertEquals(ConflictPolicy.SKIP, unknown.conflict)
        assertEquals(4, unknown.retryCount)
    }

    @Test
    fun `编码输出是合法 v1_7_1 根结构且含全部 25 字段`() {
        val root = ProfileListCodec.encode(decoded)
        assertEquals(1, root.getInt("version"))
        val array = root.getJSONArray("profiles")
        assertEquals(5, array.length())
        val keys = array.getJSONObject(0).keys().asSequence().toSet()
        assertEquals(PROFILE_FIELDS, keys)
        assertFalse(root.has("schemaVersion")) // schemaVersion 归 JsonStore，不归 codec
    }

    @Test
    fun `规范样本往返语义等价`() {
        val canonical = JSONObject()
            .put("version", 1)
            .put("profiles", JSONArray(listOf(fixture.getJSONArray("profiles").getJSONObject(0))))
        val root = ProfileListCodec.encode(ProfileListCodec.decode(canonical))
        JsonAssert.assertJsonEquals(canonical, root)
    }

    @Test
    fun `一次规范化后编码稳定 二次往返不再变化`() {
        val once = ProfileListCodec.encode(decoded)
        val twice = ProfileListCodec.encode(ProfileListCodec.decode(once))
        JsonAssert.assertJsonEquals(once, twice)
    }

    @Test
    fun `v1_7_1 旧解析器能读回 v2 写出的文件得到相同记录`() {
        val written = ProfileListCodec.encode(decoded)
        assertEquals(decoded, LegacyV171.profiles(written))
    }

    @Test
    fun `数组里的非对象元素被跳过 缺 profiles 视为空列表`() {
        val root = JSONObject().put("profiles", JSONArray().put("x").put(JSONObject.NULL))
        assertTrue(ProfileListCodec.decode(root).isEmpty())
        assertTrue(ProfileListCodec.decode(JSONObject()).isEmpty())
    }

    private companion object {
        val PROFILE_FIELDS = setOf(
            "id", "name", "sourceKind", "sourceTreeUri", "albumId", "albumName", "sourceLabel",
            "remoteDir", "includeVideos", "wifiOnly", "chargingOnly", "autoEnabled", "autoOnOpen",
            "maxPerRun", "retryCount", "layout", "conflict", "dedup", "dedupRecycle",
            "parallelUpload", "wifiSsid", "scheduleEnabled", "scheduleDays",
            "scheduleStartMinute", "scheduleWindowHours",
        )
    }
}
