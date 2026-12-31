package com.dsh.photobak.domain.plan

import com.dsh.photobak.domain.model.ConflictPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同名文件策略：远端已存在同名文件时到底传不传、叫什么名字。
 * 这是"重复文件跳过"与"不覆盖别人数据"两条底线的交界处，必须逐个策略锁死。
 */
class ConflictDecisionTest {

    private fun existing(vararg names: String): (String) -> Boolean {
        val set = names.toSet()
        return { it in set }
    }

    @Test
    fun `远端没有同名文件时直接用原名`() {
        val resolved = ConflictDecision.resolve("IMG_0001.jpg", ConflictPolicy.SKIP, existing())
        assertTrue(resolved is ConflictResolution.Use)
        resolved as ConflictResolution.Use
        assertEquals("IMG_0001.jpg", resolved.name)
        assertFalse(resolved.overwrite)
    }

    @Test
    fun `跳过策略不覆盖`() {
        val resolved = ConflictDecision.resolve(
            "IMG_0001.jpg", ConflictPolicy.SKIP, existing("IMG_0001.jpg")
        )
        assertEquals(ConflictResolution.Skip, resolved)
    }

    @Test
    fun `覆盖策略沿用原名并要求覆盖`() {
        val resolved = ConflictDecision.resolve(
            "IMG_0001.jpg", ConflictPolicy.OVERWRITE, existing("IMG_0001.jpg")
        )
        resolved as ConflictResolution.Use
        assertEquals("IMG_0001.jpg", resolved.name)
        assertTrue(resolved.overwrite)
    }

    @Test
    fun `重命名策略跳过已占用的序号`() {
        val resolved = ConflictDecision.resolve(
            "IMG_0001.jpg",
            ConflictPolicy.RENAME,
            existing("IMG_0001.jpg", "IMG_0001 (1).jpg", "IMG_0001 (2).jpg")
        )
        resolved as ConflictResolution.Use
        assertEquals("IMG_0001 (3).jpg", resolved.name)
        assertFalse(resolved.overwrite)
    }

    @Test
    fun `重命名尝试超过上限时宁可不传`() {
        val always = { _: String -> true }
        val resolved = ConflictDecision.resolve("IMG_0001.jpg", ConflictPolicy.RENAME, always)
        assertEquals(ConflictResolution.Skip, resolved)
    }
}
