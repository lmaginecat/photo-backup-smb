package com.dsh.photobak.data

import com.dsh.photobak.data.codec.ProfileListCodec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务配置的序列化兼容性。
 *
 * 用户的配置存在 profiles.json 里，升级不能丢任务——尤其是从 1.2.x 升到
 * 1.3.x 时新增了相册源、保存类型、同名策略等字段，老 JSON 必须能读。
 */
class BackupProfileTest {

    @Test
    fun `老版本配置读出来是目录源加平铺跳过`() {
        val legacy = JSONObject()
            .put("id", "p1")
            .put("name", "Camera")
            .put("sourceTreeUri", "content://tree/primary%3ADCIM%2FCamera")
            .put("sourceLabel", "内部存储/DCIM/Camera")
            .put("remoteDir", "photo backup")
            .put("includeVideos", true)
            .put("wifiOnly", true)
            .put("autoEnabled", true)
            .put("maxPerRun", 300)

        val profile = ProfileListCodec.decodeProfile(legacy)
        assertEquals(SourceKind.FOLDER, profile.sourceKind)
        assertEquals(Layout.FLAT, profile.layout)
        assertEquals(ConflictPolicy.SKIP, profile.conflict)
        assertEquals(2, profile.retryCount)
        assertFalse(profile.autoOnOpen)
        // 去重会删远端文件，老配置必须默认关闭；回收站是新增安全能力，缺省开启
        assertFalse(profile.dedup)
        assertTrue(profile.dedupRecycle)
        assertTrue(profile.isValid)
        assertEquals("内部存储/DCIM/Camera", profile.displaySource)
    }

    @Test
    fun `相册源通过序列化往返保持一致`() {
        val profile = BackupProfile(
            id = "p2",
            name = "旅途",
            sourceKind = SourceKind.ALBUM,
            albumId = 1234L,
            albumName = "cycling",
            sourceLabel = "相册 · cycling",
            remoteDir = "库/图片",
            includeVideos = false,
            layout = Layout.YEAR_MONTH,
            conflict = ConflictPolicy.RENAME,
            retryCount = 3,
            autoOnOpen = true,
            dedup = true,
        )

        val restored = ProfileListCodec.decodeProfile(ProfileListCodec.encodeProfile(profile))
        assertEquals(SourceKind.ALBUM, restored.sourceKind)
        assertEquals(1234L, restored.albumId)
        assertEquals("cycling", restored.albumName)
        assertEquals(Layout.YEAR_MONTH, restored.layout)
        assertEquals(ConflictPolicy.RENAME, restored.conflict)
        assertEquals(3, restored.retryCount)
        assertTrue(restored.autoOnOpen)
        assertTrue(restored.dedup)
        assertEquals("相册 · cycling", restored.displaySource)
        assertTrue(restored.isValid)
    }

    @Test
    fun `相册没有 bucketId 视为配置不完整`() {
        val profile = BackupProfile(
            name = "空相册",
            sourceKind = SourceKind.ALBUM,
            albumId = 0L,
        )
        assertFalse(profile.isValid)
    }

    /**
     * 回归：MediaStore 的 bucket_id 是路径哈希，真机上大量为负数
     * （DCIM/Camera = -1234567890）。早期版本用 `albumId > 0` 判有效、
     * `bucketId <= 0` 过滤列表，导致相册列表只剩正数 id 的几个。
     */
    @Test
    fun `负数 bucketId 的相册依然有效`() {
        val profile = BackupProfile(
            name = "相机",
            sourceKind = SourceKind.ALBUM,
            albumId = -1234567890L,
            albumName = "Camera",
        )
        assertTrue(profile.isValid)

        val restored = ProfileListCodec.decodeProfile(ProfileListCodec.encodeProfile(profile))
        assertEquals(-1234567890L, restored.albumId)
        assertTrue(restored.isValid)
    }

    @Test
    fun `缺少 sourceKind 但有 albumId 时按相册源处理`() {
        val json = JSONObject()
            .put("name", "bb")
            .put("albumId", 99L)
            .put("albumName", "bb")

        val profile = ProfileListCodec.decodeProfile(json)
        assertEquals(SourceKind.ALBUM, profile.sourceKind)
        assertTrue(profile.isValid)
    }

    @Test
    fun `去重回收站开关随配置往返`() {
        val profile = BackupProfile(
            name = "关闭回收站",
            sourceKind = SourceKind.ALBUM,
            albumId = 7L,
            dedup = true,
            dedupRecycle = false,
        )
        val restored = ProfileListCodec.decodeProfile(ProfileListCodec.encodeProfile(profile))
        assertTrue(restored.dedup)
        assertFalse(restored.dedupRecycle)
    }

    @Test
    fun `重试次数越界会被夹到合理范围`() {
        val json = JSONObject().put("name", "x").put("retryCount", 99)
        assertEquals(5, ProfileListCodec.decodeProfile(json).retryCount)

        val negative = JSONObject().put("name", "x").put("retryCount", -3)
        assertEquals(0, ProfileListCodec.decodeProfile(negative).retryCount)
    }

    @Test
    fun `老配置默认开启并行上传 不绑定 Wi-Fi 不启用定时窗口`() {
        val legacy = JSONObject().put("name", "old")
        val profile = ProfileListCodec.decodeProfile(legacy)
        assertTrue(profile.parallelUpload)
        assertEquals("", profile.wifiSsid)
        assertFalse(profile.scheduleEnabled)
        assertEquals("1,2,3,4,5,6,7", profile.scheduleDays)
        assertEquals(120, profile.scheduleStartMinute)
        assertEquals(2, profile.scheduleWindowHours)
    }

    @Test
    fun `并行上传 Wi-Fi 绑定与定时窗口随配置往返`() {
        val profile = BackupProfile(
            name = "night",
            sourceKind = SourceKind.ALBUM,
            albumId = 8L,
            parallelUpload = false,
            wifiSsid = "HomeWiFi",
            scheduleEnabled = true,
            scheduleDays = "1,3,5",
            scheduleStartMinute = 23 * 60,
            scheduleWindowHours = 3,
        )
        val restored = ProfileListCodec.decodeProfile(ProfileListCodec.encodeProfile(profile))
        assertFalse(restored.parallelUpload)
        assertEquals("HomeWiFi", restored.wifiSsid)
        assertTrue(restored.scheduleEnabled)
        assertEquals("1,3,5", restored.scheduleDays)
        assertEquals(23 * 60, restored.scheduleStartMinute)
        assertEquals(3, restored.scheduleWindowHours)
    }

    @Test
    fun `定时窗口参数越界会被夹到合理范围`() {
        val json = JSONObject().put("name", "x")
            .put("scheduleStartMinute", 5000)
            .put("scheduleWindowHours", 99)
        val profile = ProfileListCodec.decodeProfile(json)
        assertEquals(1439, profile.scheduleStartMinute)
        assertEquals(6, profile.scheduleWindowHours)

        val low = JSONObject().put("name", "x").put("scheduleWindowHours", 0)
        assertEquals(1, ProfileListCodec.decodeProfile(low).scheduleWindowHours)
    }
}
