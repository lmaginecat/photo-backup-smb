package com.dsh.photobak.ui.main

import com.dsh.photobak.data.BackupStatus

/**
 * 首页统一配色：从 MainActivity 的 companion 移来集中管理。
 *
 * 颜色是纯 Int（ARGB 字面量），不依赖 Android 类，可以在 JVM 单测里断言具体色值。
 */
object MainColors {

    /** "进行中"的统一配色（蓝），与"成功"的绿、"异常"的红区分开。 */
    const val RUNNING = 0xFF1565C0.toInt()

    /** "排队中"用橙色：不是错误，也不等于正在跑，需要和两者都区分开。 */
    const val QUEUED = 0xFFEF6C00.toInt()

    /** "已暂停"沿用橙色警示态：进度停住但任务并未结束。 */
    const val PAUSED = 0xFFEF6C00.toInt()

    /** 中性灰：空闲 / 数据过期。 */
    const val GRAY = 0xFF757575.toInt()

    /** 成功绿。 */
    const val GREEN = 0xFF1F6F5C.toInt()

    /** 失败红。 */
    const val RED = 0xFFC62828.toInt()

    /** 部分成功橙。 */
    const val PARTIAL_ORANGE = 0xFFEF6C00.toInt()

    /** 权限体检卡里的"已授权"绿。 */
    const val PERM_OK = 0xFF1F6F5C.toInt()

    /** 权限体检卡里的"未授权"红。 */
    const val PERM_MISSING = 0xFFC62828.toInt()
}

/** 任务卡片上「上次执行结果」的状态文字颜色。 */
fun stateColor(status: BackupStatus?): Int = when (status) {
    null -> MainColors.GRAY
    BackupStatus.RUNNING -> MainColors.RUNNING
    BackupStatus.FAILED -> MainColors.RED
    BackupStatus.PARTIAL -> MainColors.PARTIAL_ORANGE
    else -> MainColors.GREEN
}
