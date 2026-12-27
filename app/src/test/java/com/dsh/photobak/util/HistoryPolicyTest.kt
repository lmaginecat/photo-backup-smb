package com.dsh.photobak.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「无新文件」轮次的备份记录写入策略：
 * 自动检查空轮次不写记录（防止历史被刷成数万条），手动执行与有实际去重产出的轮次照常记录。
 */
class HistoryPolicyTest {

    @Test
    fun `自动检查且无新文件不写历史`() {
        assertFalse(HistoryPolicy.recordNoNewFiles(automatic = true, deduped = 0))
    }

    @Test
    fun `自动检查但清理了重复副本仍写历史`() {
        assertTrue(HistoryPolicy.recordNoNewFiles(automatic = true, deduped = 1))
    }

    @Test
    fun `手动执行无新文件也写历史`() {
        assertTrue(HistoryPolicy.recordNoNewFiles(automatic = false, deduped = 0))
        assertTrue(HistoryPolicy.recordNoNewFiles(automatic = false, deduped = 3))
    }
}
