package com.dsh.photobak.domain.schedule

import java.time.LocalDateTime

/**
 * 自定义定时窗口（纯 JVM，便于单测）。
 *
 * 语义：只在「星期几 + 开始时间 + 窗口时长」描述的窗口内允许自动备份；
 * 窗口跨午夜时按前一天算起（如周一 23:00 起 3 小时，周二 01:30 仍算周一窗口）。
 * 自动任务在窗口外、或窗口内 Wi-Fi/充电等条件不满足时跳过并记入历史。
 */
object ScheduleWindow {

    const val MIN_HOURS = 1
    const val MAX_HOURS = 6
    const val DEFAULT_START_MINUTE = 2 * 60
    const val DEFAULT_WINDOW_HOURS = 2

    val ALL_DAYS: Set<Int> = setOf(1, 2, 3, 4, 5, 6, 7)

    private val DAY_LABELS = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

    /** 解析逗号分隔的 ISO 星期（1=周一 .. 7=周日）；非法项忽略。 */
    fun parseDays(text: String): Set<Int> =
        text.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..7 }.toSet()

    fun formatDays(days: Set<Int>): String = ALL_DAYS.filter { it in days }.joinToString(",")

    fun dayLabel(day: Int): String = DAY_LABELS[(day - 1).coerceIn(0, 6)]

    /**
     * @param now 当前本地时间
     * @param days 允许的星期集合；空集合视为每天
     * @param startMinute 窗口开始时间（距零点分钟数）
     * @param windowHours 窗口时长（1..6 小时）
     */
    fun inWindow(
        now: LocalDateTime,
        days: Set<Int>,
        startMinute: Int,
        windowHours: Int,
    ): Boolean {
        if (days.isEmpty()) return true
        val start = startMinute.coerceIn(0, 24 * 60 - 1)
        val hours = windowHours.coerceIn(MIN_HOURS, MAX_HOURS)
        // 只需检查今天与昨天：窗口最长 6 小时，不可能跨两天以上
        for (offset in 0..1) {
            val date = now.toLocalDate().minusDays(offset.toLong())
            if (date.dayOfWeek.value !in days) continue
            val begin = date.atStartOfDay().plusMinutes(start.toLong())
            val end = begin.plusHours(hours.toLong())
            if (!now.isBefore(begin) && now.isBefore(end)) return true
        }
        return false
    }

    /** 下一次窗口开始的本地时间（严格晚于 [now]）；没有可用星期时返回 null。 */
    fun nextStart(now: LocalDateTime, days: Set<Int>, startMinute: Int): LocalDateTime? {
        if (days.isEmpty()) return null
        val start = startMinute.coerceIn(0, 24 * 60 - 1)
        for (offset in 0..7) {
            val date = now.toLocalDate().plusDays(offset.toLong())
            if (date.dayOfWeek.value !in days) continue
            val begin = date.atStartOfDay().plusMinutes(start.toLong())
            if (begin.isAfter(now)) return begin
        }
        return null
    }

    /** 界面展示与历史提示用的一句话说明。 */
    fun describe(days: Set<Int>, startMinute: Int, windowHours: Int): String {
        val dayText = when {
            days.isEmpty() || days == ALL_DAYS -> "每天"
            else -> ALL_DAYS.filter { it in days }.joinToString("、") { dayLabel(it) }
        }
        val minute = startMinute.coerceIn(0, 24 * 60 - 1)
        val hh = "%02d:%02d".format(minute / 60, minute % 60)
        return "$dayText $hh 起 ${windowHours.coerceIn(MIN_HOURS, MAX_HOURS)} 小时"
    }

    /** 解析 `HH:mm` 为距零点分钟数；格式不合法返回 null。 */
    fun parseTime(text: String): Int? {
        val parts = text.trim().split(':')
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    fun formatTime(minute: Int): String {
        val safe = minute.coerceIn(0, 24 * 60 - 1)
        return "%02d:%02d".format(safe / 60, safe % 60)
    }
}
