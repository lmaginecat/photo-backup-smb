package com.dsh.photobak.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 时间文案曾在英文系统上把 `0 minutes ago` 塞进中文界面——
 * `DateUtils` 跟随系统语言，这里改成自己算，顺带把边界固定下来。
 */
class FormatsTest {

    private val now = 1_700_000_000_000L

    @Test
    fun `一分钟内显示刚刚`() {
        assertEquals("刚刚", Formats.relative(now - 30_000L, now))
        assertEquals("刚刚", Formats.relative(now, now))
    }

    @Test
    fun `分钟与小时`() {
        assertEquals("5 分钟前", Formats.relative(now - 5 * 60_000L, now))
        assertEquals("59 分钟前", Formats.relative(now - 59 * 60_000L, now))
        assertEquals("3 小时前", Formats.relative(now - 3 * 3_600_000L, now))
        assertEquals("23 小时前", Formats.relative(now - 23 * 3_600_000L, now))
    }

    @Test
    fun `超过一天显示天数`() {
        assertEquals("1 天前", Formats.relative(now - 86_400_000L, now))
        assertEquals("6 天前", Formats.relative(now - 6 * 86_400_000L, now))
    }

    @Test
    fun `一周以上回落到日期`() {
        val text = Formats.relative(now - 30L * 86_400_000L, now)
        // 具体日期随时区变化，只校验形态
        assert(Regex("\\d{2}-\\d{2} \\d{2}:\\d{2}").matches(text)) { "实际是 $text" }
    }

    @Test
    fun `没有记录时显示从未`() {
        assertEquals("从未", Formats.relative(0L, now))
        assertEquals("从未", Formats.relative(-1L, now))
    }
}
