package com.dsh.photobak.util

import com.dsh.photobak.data.BackupRecord

/** 备份记录的快捷筛选项。 */
enum class HistoryFilter { ALL, SUCCESS, FAILED }

/**
 * 备份记录快捷筛选：**按文件级上传结果，不看任务状态**。
 *
 * 口径：
 * - 有上传成功 = [BackupRecord.uploaded] > 0，即本批次至少有一个文件成功上传
 * - 有上传失败 = [BackupRecord.failed] > 0，即本批次至少有一个文件上传失败
 * - 部分失败（两者都 > 0）会同时命中两个筛选；无新文件/无上传结果（都为 0）只在「全部」出现
 * - Tab 文案刻意用「有」而非「仅」：「仅成功」容易被误读成「全部上传成功」，而实际口径是「至少一个」
 * - 任务状态 SUCCESS/FAILED/PARTIAL、是否被判定为中断，都不参与筛选
 */
object HistoryFiltering {

    fun matches(filter: HistoryFilter, record: BackupRecord): Boolean = when (filter) {
        HistoryFilter.ALL -> true
        HistoryFilter.SUCCESS -> record.uploaded > 0
        HistoryFilter.FAILED -> record.failed > 0
    }

    fun apply(
        records: List<BackupRecord>,
        filter: HistoryFilter,
    ): List<BackupRecord> = if (filter == HistoryFilter.ALL) {
        records
    } else {
        records.filter { matches(filter, it) }
    }

    /** 空列表文案：区分「真没记录」和「当前筛选下没记录」，并给可操作的提示。 */
    fun emptyText(filter: HistoryFilter): String = when (filter) {
        HistoryFilter.ALL -> "还没有备份记录"
        HistoryFilter.SUCCESS -> "没有成功上传过文件的记录，点「全部」看看其它记录"
        HistoryFilter.FAILED -> "没有上传失败的记录，这是好事"
    }
}
