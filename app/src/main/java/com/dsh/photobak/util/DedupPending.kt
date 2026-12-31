package com.dsh.photobak.util

/**
 * 被去重安全闸拦下、等待用户确认的一轮清理。持久化在 SharedPreferences 里，
 * 进程被杀/重启后首页仍能弹出确认，而不是让用户永远等不到解释。
 *
 * JSON 编解码见 `data/codec/DedupPendingCodec`（模型不依赖 org.json）。
 */
data class DedupPending(
    val profileId: String,
    val profileName: String,
    val share: String,
    val remoteDir: String,
    val deleteCount: Int,
    val groups: Int,
    /** 前几条待删路径，让用户在确认前能看清到底要删什么。 */
    val samplePaths: List<String>,
    val createdAt: Long,
)
