package com.dsh.photobak.ui

import com.dsh.photobak.ui.main.LogBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页日志区增量渲染缓冲（从 MainActivity 抽出的纯逻辑）。
 *
 * 覆盖增量判断、文本拼接、截断阈值与清空——这些规则错了会表现为
 * 「日志重复追加」或「日志框反复上下滑动」。
 */
class LogBufferTest {

    @Test
    fun `空缓冲时全量都是新增行`() {
        val buffer = LogBuffer()
        assertEquals(listOf("a", "b"), buffer.appendable(listOf("a", "b")))
    }

    @Test
    fun `追加后只返回新增的行并更新拼接文本`() {
        val buffer = LogBuffer()
        buffer.append(listOf("a", "b"))
        assertEquals(listOf("c"), buffer.appendable(listOf("a", "b", "c")))

        val chunk = buffer.append(listOf("c"))
        assertEquals("\nc", chunk)
        // 锚点（最后一行 c）已与新列表末尾对齐 → 没有新增
        assertEquals(emptyList<String>(), buffer.appendable(listOf("a", "b", "c")))
    }

    @Test
    fun `首次追加不带换行前缀`() {
        val buffer = LogBuffer()
        val chunk = buffer.append(listOf("a", "b"))
        assertEquals("a\nb", chunk)
    }

    @Test
    fun `空的新增列表返回空文本且不追加`() {
        val buffer = LogBuffer()
        buffer.append(listOf("a"))
        val chunk = buffer.append(emptyList())
        assertEquals("", chunk)
        assertEquals(1, buffer.size)
    }

    @Test
    fun `锚点行被裁掉时无法增量`() {
        val buffer = LogBuffer()
        buffer.append(listOf("old-1", "old-2"))
        assertNull(buffer.appendable(listOf("new-1")))
    }

    @Test
    fun `rebuild 整体替换缓冲内容`() {
        val buffer = LogBuffer()
        buffer.append(listOf("a", "b"))
        val text = buffer.rebuild(listOf("x", "y", "z"))
        assertEquals("x\ny\nz", text)
        assertEquals(3, buffer.size)
        assertEquals(emptyList<String>(), buffer.appendable(listOf("x", "y", "z")))
    }

    @Test
    fun `超过上限需要压缩且只留后半段`() {
        val buffer = LogBuffer()
        val lines = (1..2001).map { "line-$it" }
        buffer.append(lines)
        assertTrue(buffer.shouldCompact(2000))
        val kept = buffer.compacted(2000)
        assertEquals(1000, kept.size)
        assertEquals("line-1002", kept.first())
        assertEquals("line-2001", kept.last())

        val small = LogBuffer()
        small.append(listOf("a"))
        assertFalse(small.shouldCompact(2000))
    }

    @Test
    fun `clear 清空所有状态`() {
        val buffer = LogBuffer()
        buffer.append(listOf("a", "b"))
        buffer.clear()
        assertEquals(0, buffer.size)
        assertEquals(listOf("fresh"), buffer.appendable(listOf("fresh")))
    }
}
