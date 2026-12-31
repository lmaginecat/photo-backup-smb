package com.dsh.photobak.core.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 进程内日志总线：格式、容量、清理、sink、实例隔离（迁移自 v1 `LogBus`）。 */
class LogStoreTest {

    private fun stamp(millis: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(millis))

    @Test
    fun `日志按时间戳格式追加`() {
        val store = LogStore(clock = { 1_000L })
        store.log("hello")
        store.log("world")
        assertEquals(
            listOf("${stamp(1_000L)}  hello", "${stamp(1_000L)}  world"),
            store.lines.value,
        )
    }

    @Test
    fun `只保留最近 maxLines 行`() {
        val store = LogStore(clock = { 0L }, maxLines = 3)
        (1..5).forEach { store.log("m$it") }
        val lines = store.lines.value
        assertEquals(3, lines.size)
        assertTrue(lines[0].endsWith("  m3"))
        assertTrue(lines[1].endsWith("  m4"))
        assertTrue(lines[2].endsWith("  m5"))
    }

    @Test
    fun `默认保留500行`() {
        val store = LogStore(clock = { 0L })
        (1..505).forEach { store.log("m$it") }
        assertEquals(500, store.lines.value.size)
        assertTrue(store.lines.value.first().endsWith("  m6"))
    }

    @Test
    fun `sink 收到原始消息且 clear 清空列表`() {
        val got = ArrayList<String>()
        val store = LogStore(clock = { 0L }, sink = { got += it })
        store.log("a")
        store.log("b")
        assertEquals(listOf("a", "b"), got)
        store.clear()
        assertTrue(store.lines.value.isEmpty())
        // clear 之后再写仍可正常追加
        store.log("c")
        assertEquals(1, store.lines.value.size)
    }

    @Test
    fun `两个实例互不影响`() {
        val a = LogStore(clock = { 0L }, maxLines = 10)
        val b = LogStore(clock = { 0L }, maxLines = 10)
        a.log("only-a")
        assertTrue(b.lines.value.isEmpty())
        b.log("only-b")
        assertEquals(1, a.lines.value.size)
        assertEquals(1, b.lines.value.size)
        assertTrue(b.lines.value[0].endsWith("  only-b"))
    }
}
