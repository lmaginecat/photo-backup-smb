package com.dsh.photobak.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 日志增量算法。
 *
 * 背景：界面把日志渲染在可滚动的 TextView 里，整体 setText 会把滚动位置打回顶部，
 * 再被 fullScroll 拽回底部——备份时每秒几行，看上去就是日志框在反复上下滑动。
 * 这里保证只追加新行，并且用「已渲染的最后一行」做锚点。
 */
class LogDiffTest {

    @Test
    fun `首次渲染把全部行都当作新增`() {
        val incoming = listOf("a", "b", "c")
        assertEquals(incoming, LogDiff.delta(emptyList(), incoming))
    }

    @Test
    fun `只返回锚点之后的新行`() {
        val shown = listOf("a", "b")
        val incoming = listOf("a", "b", "c", "d")
        assertEquals(listOf("c", "d"), LogDiff.delta(shown, incoming))
    }

    @Test
    fun `没有新行时返回空列表而不是 null`() {
        val shown = listOf("a", "b")
        assertEquals(emptyList<String>(), LogDiff.delta(shown, listOf("a", "b")))
    }

    @Test
    fun `锚点被 500 行上限裁掉时要求整体重设`() {
        val shown = listOf("old-1", "old-2")
        val incoming = listOf("new-1", "new-2")
        assertNull(LogDiff.delta(shown, incoming))
    }

    @Test
    fun `同一行重复出现时按最后一次出现取增量`() {
        val shown = listOf("a", "相同的一行")
        val incoming = listOf("a", "相同的一行", "b", "相同的一行", "c")
        // 锚点取最后一次出现的位置，避免把 b 重复追加
        assertEquals(listOf("c"), LogDiff.delta(shown, incoming))
    }

    @Test
    fun `日志被清空时要求整体重设`() {
        assertNull(LogDiff.delta(listOf("a"), emptyList()))
    }
}
