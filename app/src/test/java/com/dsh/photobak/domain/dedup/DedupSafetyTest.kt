package com.dsh.photobak.domain.dedup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 去重安全闸：小批量放行，批量达到阈值先拦下等确认。 */
class DedupSafetyTest {

    private fun plan(deletes: Int, groups: Int = deletes, files: Int = deletes * 2) =
        RemoteDedup.Plan(
            deletes = (0 until deletes).map {
                RemoteDedup.Delete("B/$it.jpg", "$it.jpg", 100L, 1L, "A/$it.jpg", 2L)
            },
            groups = groups,
            files = files,
            truncated = false,
        )

    @Test
    fun `没有重复副本时不拦截`() {
        assertNull(DedupSafety.evaluate(plan(0, 0, 10)))
    }

    @Test
    fun `小批量删除直接放行`() {
        assertNull(DedupSafety.evaluate(plan(1)))
        assertNull(DedupSafety.evaluate(plan(19)))
    }

    @Test
    fun `达到二十项触发安全闸`() {
        val verdict = DedupSafety.evaluate(plan(20))
        assertNotNull(verdict)
        assertTrue(verdict!!.blocked)
        assertEquals(20, verdict.count)
        assertEquals(20, verdict.groups)
        assertTrue(verdict.message.contains("20"))
    }

    @Test
    fun `超过阈值同样拦截`() {
        val verdict = DedupSafety.evaluate(plan(500, groups = 300, files = 900))
        assertTrue(verdict!!.blocked)
        assertEquals(500, verdict.count)
    }

    @Test
    fun `删除数不足重复组一半时不拦截`() {
        // 极端构造：100 组但只计划删 20 项（20 < 100/2）→ 不触发
        assertNull(DedupSafety.evaluate(plan(20, groups = 100, files = 200)))
    }
}
