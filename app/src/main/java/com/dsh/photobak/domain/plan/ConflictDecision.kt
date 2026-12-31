package com.dsh.photobak.domain.plan

import com.dsh.photobak.domain.model.ConflictPolicy
import com.dsh.photobak.domain.path.RemotePath

/** 同名文件的处理结果。 */
sealed class ConflictResolution {
    /** 远端已有同名文件，按策略跳过。 */
    data object Skip : ConflictResolution()

    /** 使用 [name] 上传；[overwrite] 为真表示要覆盖已存在的同名文件。 */
    data class Use(val name: String, val overwrite: Boolean) : ConflictResolution()
}

/**
 * 远端同名文件的决策逻辑，与 IO 完全解耦（存在性通过回调注入），
 * 便于单测覆盖三种策略与重命名上限。
 */
object ConflictDecision {

    /** 重命名的最大尝试次数，防止目标目录里堆积海量同名文件时死循环。 */
    const val MAX_RENAME_ATTEMPTS = 200

    fun resolve(
        originalName: String,
        policy: ConflictPolicy,
        exists: (String) -> Boolean,
    ): ConflictResolution {
        if (!exists(originalName)) return ConflictResolution.Use(originalName, overwrite = false)

        return when (policy) {
            ConflictPolicy.SKIP -> ConflictResolution.Skip
            ConflictPolicy.OVERWRITE -> ConflictResolution.Use(originalName, overwrite = true)
            ConflictPolicy.RENAME -> {
                for (index in 1..MAX_RENAME_ATTEMPTS) {
                    val candidate = RemotePath.withSuffix(originalName, index)
                    if (!exists(candidate)) {
                        return ConflictResolution.Use(candidate, overwrite = false)
                    }
                }
                // 极端情况（同名超过 200 份）宁可跳过，也不要覆盖别人的文件
                ConflictResolution.Skip
            }
        }
    }
}
