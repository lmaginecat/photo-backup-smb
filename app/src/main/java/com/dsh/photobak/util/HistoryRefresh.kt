package com.dsh.photobak.util

import com.dsh.photobak.data.BackupRecord

/**
 * 备份记录页「刷新」的结果决策（纯 JVM）。
 *
 * 关键点：读取失败时**必须保留旧列表**。原来的实现用
 * `runCatching { ... }.getOrDefault(emptyList())`，一次读取异常就会把用户眼前
 * 的记录清空，看起来像「记录全丢了」——这是比不刷新更糟的假象。
 *
 * 另外区分首次加载与手动刷新：手动刷新成功给「已刷新」反馈，首次加载不打扰。
 */
object HistoryRefresh {

    data class Result(
        val records: List<BackupRecord>?,
        val errorText: String?,
    )

    data class Applied(
        val records: List<BackupRecord>,
        val toast: String?,
        val failed: Boolean,
    )

    /**
     * @param current 刷新前已在界面上的列表（失败时原样保留）
     * @param manual true=用户点了刷新按钮，false=进入页面首次加载
     */
    fun apply(current: List<BackupRecord>, result: Result, manual: Boolean): Applied {
        if (result.errorText == null && result.records != null) {
            return Applied(
                records = result.records,
                toast = if (manual) "已刷新" else null,
                failed = false,
            )
        }
        val reason = result.errorText?.takeIf { it.isNotBlank() } ?: "未知错误"
        return Applied(
            records = current,
            toast = if (manual) "刷新失败：$reason" else "读取备份记录失败：$reason",
            failed = true,
        )
    }
}
