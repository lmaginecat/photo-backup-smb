package com.dsh.photobak.testutil

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.FileLog
import com.dsh.photobak.domain.model.ConflictPolicy
import com.dsh.photobak.domain.model.Layout
import com.dsh.photobak.domain.model.SourceKind
import com.dsh.photobak.util.DedupLedger
import com.dsh.photobak.util.DedupPending
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * v1.7.1 旧解析算法的参照实现（仅测试用）。
 *
 * 逐字抄录自 v1.7.1 的模型 `fromJson` / `DedupStore.read` / `IndexCodec.decode`，
 * 用来验证「v2 写出的文件被 v1.7.1 覆盖安装读回相同结果」（C3 可回退）。
 * 业务代码改动时不要改这里——它代表历史版本，保持原样才有对照意义。
 */
object LegacyV171 {

    data class LegacyIndex(
        val scope: String,
        val entries: Map<String, String>,
        val legacy: Boolean,
    )

    fun profiles(root: JSONObject): List<BackupProfile> {
        val array = root.optJSONArray("profiles") ?: JSONArray()
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { o ->
                val albumId = o.optLong("albumId", 0L)
                val kind = SourceKind.fromName(o.optString("sourceKind"))
                    ?: if (albumId != 0L) SourceKind.ALBUM else SourceKind.FOLDER
                BackupProfile(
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

    fun records(root: JSONObject): List<BackupRecord> {
        val array = root.optJSONArray("records") ?: JSONArray()
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { o ->
                BackupRecord(
                    id = o.optString("id"),
                    profileId = o.optString("profileId"),
                    profileName = o.optString("profileName"),
                    sourceLabel = o.optString("sourceLabel"),
                    targetPath = o.optString("targetPath"),
                    trigger = o.optString("trigger"),
                    startedAt = o.optLong("startedAt"),
                    finishedAt = o.optLong("finishedAt"),
                    status = BackupStatus.fromName(o.optString("status")),
                    uploaded = o.optInt("uploaded"),
                    failed = o.optInt("failed"),
                    skipped = o.optInt("skipped"),
                    deduped = o.optInt("deduped"),
                    remaining = o.optInt("remaining"),
                    scanned = o.optInt("scanned"),
                    bytes = o.optLong("bytes"),
                    fullScan = o.optBoolean("fullScan", false),
                    message = o.optString("message"),
                )
            }
        }
    }

    fun fileLogs(root: JSONObject): List<FileLog> {
        val array = root.optJSONArray("entries") ?: JSONArray()
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { o ->
                FileLog(
                    batchId = o.optString("batchId"),
                    profileId = o.optString("profileId"),
                    name = o.optString("name"),
                    remotePath = o.optString("remotePath"),
                    size = o.optLong("size"),
                    action = FileAction.fromName(o.optString("action")),
                    message = o.optString("message"),
                    at = o.optLong("at"),
                )
            }
        }
    }

    fun dedupEntries(root: JSONObject): List<DedupLedger.Entry> {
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

    fun dedupPending(text: String): DedupPending? = runCatching {
        val o = JSONObject(text)
        val profileId = o.optString("profileId").trim()
        if (profileId.isEmpty()) return@runCatching null
        val count = o.optInt("deleteCount", 0)
        if (count <= 0) return@runCatching null
        val array = o.optJSONArray("samplePaths") ?: JSONArray()
        val samples = (0 until array.length()).mapNotNull { index ->
            array.optString(index).takeIf { it.isNotBlank() }
        }
        DedupPending(
            profileId = profileId,
            profileName = o.optString("profileName"),
            share = o.optString("share"),
            remoteDir = o.optString("remoteDir"),
            deleteCount = count,
            groups = o.optInt("groups", 0),
            samplePaths = samples,
            createdAt = o.optLong("createdAt", 0L),
        )
    }.getOrNull()

    fun index(root: JSONObject): LegacyIndex {
        val entries = LinkedHashMap<String, String>()
        val keys = root.optJSONArray("keys") ?: JSONArray()
        for (i in 0 until keys.length()) {
            val key = keys.optString(i)
            if (key.isNotEmpty()) entries[key] = ""
        }
        val hashes = root.optJSONObject("hashes")
        if (hashes != null) {
            for (key in hashes.keys()) {
                val hash = hashes.optString(key).trim()
                if (hash.isEmpty()) continue
                entries[key] = hash
            }
        }
        return LegacyIndex(
            scope = root.optString("scope"),
            entries = entries,
            legacy = root.optInt("version", 1) < 2,
        )
    }
}
