package com.dsh.photobak.util

import com.dsh.photobak.data.BackupProfile

/**
 * "一键执行"的任务选择口径：只取**有效**且**开启了自动备份**的任务。
 *
 * - 无效任务（没选相册/目录、没名字）跑起来必然失败，直接排除；
 * - 没开自动备份开关的任务不在这次请求范围内——和设置项
 *   "启用后台自动备份（仅执行已开启自动的任务）"的口径一致。
 *
 * 纯 JVM 逻辑，Activity 只负责把选中的 id 交给 BackupService。
 */
object RunSelection {

    fun enabled(profiles: List<BackupProfile>): List<BackupProfile> =
        profiles.filter { it.isValid && it.autoEnabled }
}
