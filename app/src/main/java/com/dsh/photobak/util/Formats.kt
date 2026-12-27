package com.dsh.photobak.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Formats {

    fun dateTime(millis: Long): String {
        if (millis <= 0L) return "-"
        return SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
    }

    fun fullDateTime(millis: Long): String {
        if (millis <= 0L) return "-"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
    }

    /**
     * 「多久以前」。刻意不用 `DateUtils.getRelativeTimeSpanString`：它跟随系统语言，
     * 英文系统上会在中文界面里冒出 `0 minutes ago`。这里自己算，口径也统一。
     */
    fun relative(millis: Long, now: Long = System.currentTimeMillis()): String {
        if (millis <= 0L) return "从未"
        val diff = (now - millis).coerceAtLeast(0L)
        return when {
            diff < 60_000L -> "刚刚"
            diff < 3_600_000L -> "${diff / 60_000} 分钟前"
            diff < 86_400_000L -> "${diff / 3_600_000} 小时前"
            diff < 7 * 86_400_000L -> "${diff / 86_400_000} 天前"
            else -> SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
        }
    }

    fun duration(millis: Long): String = when {
        millis <= 0L -> "-"
        millis < 1000L -> "${millis}ms"
        millis < 60_000L -> "${millis / 1000} 秒"
        else -> "${millis / 60_000} 分 ${(millis % 60_000) / 1000} 秒"
    }

    fun size(bytes: Long): String = when {
        bytes <= 0L -> "0 B"
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024)
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
