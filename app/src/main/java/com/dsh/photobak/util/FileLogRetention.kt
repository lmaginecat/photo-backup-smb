package com.dsh.photobak.util

import com.dsh.photobak.data.FileLog

/**
 * 逐文件明细保留策略：**按批次原子保留，不按条目数截断**。
 *
 * 只保留 batchId 仍在有效备份记录里的明细：
 * - 记录被 120 天窗口清掉 → 该批次明细一并剔除（孤儿自动消失，不再白占空间）
 * - 记录还在 → 该批次明细整批保留（一个批次几千条也不会被 3000 条上限腰斩）
 *
 * 上限来自备份记录本身的 120 天窗口，不另设批次数/条目数上限——否则
 * "记录还在 → 明细必在"的保证就不成立。纯 JVM 逻辑，FileLogStore 写盘前调用。
 */
object FileLogRetention {

    fun retain(
        entries: List<FileLog>,
        validBatchIds: Set<String>,
    ): List<FileLog> = entries.filter { it.batchId in validBatchIds }
}
