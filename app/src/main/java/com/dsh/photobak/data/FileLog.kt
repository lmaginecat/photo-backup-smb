package com.dsh.photobak.data

import org.json.JSONObject

enum class FileAction(val label: String) {
    UPLOADED("已上传"),
    SKIPPED("已跳过"),
    FAILED("失败"),
    /** 跨目录去重时删除的较旧副本。删的是远端文件，必须留痕。 */
    DEDUP("已去重"),

    /** 上传前空间预检发现远端放不下，留待下次（不写索引，下轮会重试）。 */
    DEFERRED("待下次");

    companion object {
        fun fromName(value: String): FileAction =
            values().firstOrNull { it.name == value } ?: FAILED
    }
}

/**
 * 单个文件的上传明细，挂在某一次执行（[batchId] = BackupRecord.id）下面。
 *
 * 备份记录回答"这次跑得怎么样"，文件记录回答"到底哪个文件没上去、为什么"。
 * 两者分开存，是因为明细量级远大于汇总，混在一起会让历史列表的读写变慢。
 */
data class FileLog(
    val batchId: String,
    val profileId: String,
    val name: String,
    val remotePath: String,
    val size: Long,
    val action: FileAction,
    val message: String = "",
    val at: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("batchId", batchId)
        .put("profileId", profileId)
        .put("name", name)
        .put("remotePath", remotePath)
        .put("size", size)
        .put("action", action.name)
        .put("message", message)
        .put("at", at)

    companion object {
        fun fromJson(o: JSONObject): FileLog = FileLog(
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
