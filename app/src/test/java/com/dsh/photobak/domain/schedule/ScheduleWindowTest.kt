package com.dsh.photobak.domain.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** 自定义定时窗口：跨午夜、星期匹配、下一次窗口计算与文案。 */
class ScheduleWindowTest {

    private fun at(iso: String): LocalDateTime = LocalDateTime.parse(iso)

    @Test
    fun `窗口内与窗口外判定正确`() {
        val days = setOf(1, 2, 3, 4, 5, 6, 7) // 2026-12-27 是周日
        // 02:00 起 2 小时 → [02:00, 04:00)
        assertTrue(ScheduleWindow.inWindow(at("2026-12-27T02:00"), days, 120, 2))
        assertTrue(ScheduleWindow.inWindow(at("2026-12-27T03:59"), days, 120, 2))
        assertFalse(ScheduleWindow.inWindow(at("2026-12-27T04:00"), days, 120, 2))
        assertFalse(ScheduleWindow.inWindow(at("2026-12-27T01:59"), days, 120, 2))
    }

    @Test
    fun `跨午夜窗口按开始那天归属`() {
        // 2026-12-28 是周一；周一 23:00 起 3 小时 → 周二 01:30 仍算周一窗口
        val mondayOnly = setOf(1)
        assertTrue(ScheduleWindow.inWindow(at("2026-12-28T23:30"), mondayOnly, 23 * 60, 3))
        assertTrue(ScheduleWindow.inWindow(at("2026-12-29T01:30"), mondayOnly, 23 * 60, 3))
        // 周二 23:30 不属于周一窗口
        assertFalse(ScheduleWindow.inWindow(at("2026-12-29T23:30"), mondayOnly, 23 * 60, 3))
    }

    @Test
    fun `星期不匹配时窗口内也不运行`() {
        // 2026-12-27 周日（7）；只在周一运行
        assertFalse(ScheduleWindow.inWindow(at("2026-12-27T02:30"), setOf(1), 120, 2))
    }

    @Test
    fun `空星期集合按每天处理`() {
        assertTrue(ScheduleWindow.inWindow(at("2026-12-27T02:30"), emptySet(), 120, 2))
        assertNull(ScheduleWindow.nextStart(at("2026-12-27T02:30"), emptySet(), 120))
    }

    @Test
    fun `下一次开始时间严格晚于当前时刻`() {
        val days = setOf(1, 3)
        // 周日 10:00 之后最近的是周一 02:00
        assertEquals(
            at("2026-12-28T02:00"),
            ScheduleWindow.nextStart(at("2026-12-27T10:00"), days, 120)
        )
        // 周一 01:00 还在窗口开始前 → 当天 02:00
        assertEquals(
            at("2026-12-28T02:00"),
            ScheduleWindow.nextStart(at("2026-12-28T01:00"), days, 120)
        )
        // 周一 02:00 整点不算"晚于" → 下一次是周三
        assertEquals(
            at("2026-12-30T02:00"),
            ScheduleWindow.nextStart(at("2026-12-28T02:00"), days, 120)
        )
    }

    @Test
    fun `解析与格式化星期与时间`() {
        assertEquals(setOf(1, 3, 7), ScheduleWindow.parseDays("1, 3, x, 9, 7"))
        assertEquals("1,3,7", ScheduleWindow.formatDays(setOf(1, 3, 7)))
        assertEquals("周日", ScheduleWindow.dayLabel(7))
        assertEquals(120, ScheduleWindow.parseTime("02:00"))
        assertEquals(23 * 60 + 30, ScheduleWindow.parseTime("23:30"))
        assertNull(ScheduleWindow.parseTime("24:00"))
        assertNull(ScheduleWindow.parseTime("2点"))
        assertEquals("02:00", ScheduleWindow.formatTime(120))
    }

    @Test
    fun `文案包含每天与具体星期的区别`() {
        assertTrue(ScheduleWindow.describe(ScheduleWindow.ALL_DAYS, 120, 2).startsWith("每天 02:00 起 2 小时"))
        val text = ScheduleWindow.describe(setOf(1, 3), 23 * 60, 3)
        assertTrue(text.contains("周一、周三"))
        assertTrue(text.contains("23:00 起 3 小时"))
    }

    @Test
    fun `窗口时长超过范围会被夹到 1 到 6 小时`() {
        // 0 → 1 小时；9 → 6 小时
        assertTrue(ScheduleWindow.inWindow(at("2026-12-27T02:30"), setOf(7), 120, 0))
        assertFalse(ScheduleWindow.inWindow(at("2026-12-27T03:30"), setOf(7), 120, 0))
        assertTrue(ScheduleWindow.inWindow(at("2026-12-27T07:59"), setOf(7), 120, 99))
        assertFalse(ScheduleWindow.inWindow(at("2026-12-27T08:00"), setOf(7), 120, 99))
    }
}
