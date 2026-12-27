package com.dsh.photobak.data

import org.json.JSONObject
import java.util.UUID

/**
 * 一份可复用的备份配置文件（任务）。
 *
 * 源有两种（见 [SourceKind]）：相册走 MediaStore bucketId，目录走 SAF 目录树 URI。
 * 两者都只能由界面选择产生，不接受手填——手写的路径既拿不到权限，也无法保证定位。
 *
 * 连接信息不在这里，见 [SmbConnection]——多份配置共用同一台服务器。
 *
 * JSON 兼容：老版本只有 sourceTreeUri，没有 sourceKind/albumId/layout/conflict 等字段，
 * 反序列化时一律按「目录源 + 平铺 + 跳过」兜底，升级后任务照常可用。
 */
data class BackupProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val sourceKind: SourceKind = SourceKind.FOLDER,
    /** 目录源的 SAF 目录树 URI；相册源时为空。 */
    val sourceTreeUri: String = "",
    /** 相册源的 MediaStore bucket_id；目录源时为 0。 */
    val albumId: Long = 0L,
    /** 相册名（bucket_display_name），用于展示与「相册失效」提示。 */
    val albumName: String = "",
    val sourceLabel: String = "",
    val remoteDir: String = "",
    val includeVideos: Boolean = false,
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    val autoEnabled: Boolean = false,
    /** App 打开时自动执行一次（对齐 NasCabOS 的「App 打开时自动开始备份」）。 */
    val autoOnOpen: Boolean = false,
    val maxPerRun: Int = 300,
    /** 单个文件失败后的额外重试次数（不含首次尝试）。 */
    val retryCount: Int = 2,
    val layout: Layout = Layout.FLAT,
    val conflict: ConflictPolicy = ConflictPolicy.SKIP,
    /**
     * 跨目录去重：每轮结束后扫「目标目录的上一级」，同名同大小的副本只保留
     * 最近添加的一份，其余删除。默认关闭——删远端文件是不可逆操作，必须用户主动开。
     */
    val dedup: Boolean = false,
    /**
     * 去重删除先进回收站（共享根 `.photobak-recycle/<yyyyMMdd>/<原路径>`，保留 30 天）。
     * 默认开启：误删可恢复，且同共享内移动不占上传带宽；老配置缺省按开启处理。
     */
    val dedupRecycle: Boolean = true,
    /** 小文件（单个 <50MB）最多 3 路并行上传；大视频保持串行避免抢占带宽。 */
    val parallelUpload: Boolean = true,
    /** 自动触发绑定的 Wi-Fi SSID；空表示不限制。手动执行不受限制。 */
    val wifiSsid: String = "",
    /** 是否启用自定义定时窗口（自动触发只在窗口内运行）。 */
    val scheduleEnabled: Boolean = false,
    /** 允许的星期（ISO：1=周一..7=周日），逗号分隔；空视为每天。 */
    val scheduleDays: String = "1,2,3,4,5,6,7",
    /** 窗口开始时间，距零点分钟数（默认 02:00）。 */
    val scheduleStartMinute: Int = 120,
    /** 窗口时长（1–6 小时）。 */
    val scheduleWindowHours: Int = 2,
) {
    val isValid: Boolean
        get() = name.isNotBlank() && when (sourceKind) {
            SourceKind.ALBUM -> albumId != 0L
            SourceKind.FOLDER -> sourceTreeUri.isNotBlank()
        }

    val remoteDirText: String
        get() = remoteDir.ifBlank { "（共享根目录）" }

    /** 卡片上展示的源描述，缺失时给出可操作的提示。 */
    val displaySource: String
        get() = when {
            sourceKind == SourceKind.ALBUM && albumName.isNotBlank() -> "相册 · $albumName"
            sourceLabel.isNotBlank() -> sourceLabel
            sourceKind == SourceKind.FOLDER && sourceTreeUri.isNotBlank() -> sourceTreeUri
            else -> "未选择"
        }

    fun targetText(connection: SmbConnection): String = connection.uncPath(remoteDir)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("sourceKind", sourceKind.name)
        .put("sourceTreeUri", sourceTreeUri)
        .put("albumId", albumId)
        .put("albumName", albumName)
        .put("sourceLabel", sourceLabel)
        .put("remoteDir", remoteDir)
        .put("includeVideos", includeVideos)
        .put("wifiOnly", wifiOnly)
        .put("chargingOnly", chargingOnly)
        .put("autoEnabled", autoEnabled)
        .put("autoOnOpen", autoOnOpen)
        .put("maxPerRun", maxPerRun)
        .put("retryCount", retryCount)
        .put("layout", layout.name)
        .put("conflict", conflict.name)
        .put("dedup", dedup)
        .put("dedupRecycle", dedupRecycle)
        .put("parallelUpload", parallelUpload)
        .put("wifiSsid", wifiSsid)
        .put("scheduleEnabled", scheduleEnabled)
        .put("scheduleDays", scheduleDays)
        .put("scheduleStartMinute", scheduleStartMinute)
        .put("scheduleWindowHours", scheduleWindowHours)

    companion object {
        fun fromJson(o: JSONObject): BackupProfile {
            val albumId = o.optLong("albumId", 0L)
            // 老数据没有 sourceKind：有 albumId 视为相册，否则一律目录源
            val kind = SourceKind.fromName(o.optString("sourceKind"))
                ?: if (albumId != 0L) SourceKind.ALBUM else SourceKind.FOLDER

            return BackupProfile(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = o.optString("name"),
                sourceKind = kind,
                sourceTreeUri = o.optString("sourceTreeUri"),
                albumId = albumId,
                albumName = o.optString("albumName"),
                sourceLabel = o.optString("sourceLabel"),
                remoteDir = o.optString("remoteDir"),
                includeVideos = o.optBoolean("includeVideos", false),
                wifiOnly = o.optBoolean("wifiOnly", true),
                chargingOnly = o.optBoolean("chargingOnly", false),
                autoEnabled = o.optBoolean("autoEnabled", false),
                autoOnOpen = o.optBoolean("autoOnOpen", false),
                maxPerRun = o.optInt("maxPerRun", 300),
                retryCount = o.optInt("retryCount", 2).coerceIn(0, 5),
                layout = Layout.fromName(o.optString("layout")) ?: Layout.FLAT,
                conflict = ConflictPolicy.fromName(o.optString("conflict")) ?: ConflictPolicy.SKIP,
                dedup = o.optBoolean("dedup", false),
                dedupRecycle = o.optBoolean("dedupRecycle", true),
                parallelUpload = o.optBoolean("parallelUpload", true),
                wifiSsid = o.optString("wifiSsid").trim(),
                scheduleEnabled = o.optBoolean("scheduleEnabled", false),
                scheduleDays = o.optString("scheduleDays", "1,2,3,4,5,6,7"),
                scheduleStartMinute = o.optInt("scheduleStartMinute", 120).coerceIn(0, 24 * 60 - 1),
                scheduleWindowHours = o.optInt("scheduleWindowHours", 2).coerceIn(1, 6),
            )
        }
    }
}
