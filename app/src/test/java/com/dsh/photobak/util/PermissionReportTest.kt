package com.dsh.photobak.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 后台权限体检：缺项统计与提示文案。 */
class PermissionReportTest {

    @Test
    fun `全部授予时无缺项且总结为全部已设置`() {
        val items = PermissionReport.of(
            mediaGranted = true, notificationsGranted = true,
            batteryUnrestricted = true, locationGranted = true
        )
        assertEquals(4, items.size)
        assertTrue(PermissionReport.pending(items).isEmpty())
        assertTrue(PermissionReport.summary(items).contains("全部已设置"))
        items.forEach { assertTrue(it.ok) }
    }

    @Test
    fun `缺失项被逐条列出并带不同状态文案`() {
        val items = PermissionReport.of(
            mediaGranted = false, notificationsGranted = true,
            batteryUnrestricted = false, locationGranted = true
        )
        val pending = PermissionReport.pending(items)
        assertEquals(listOf("media", "battery"), pending.map { it.key })
        val summary = PermissionReport.summary(items)
        assertTrue(summary.contains("2 项"))
        assertTrue(summary.contains("相册读取权限"))
        assertTrue(summary.contains("忽略电池优化"))
        assertFalse(summary.contains("通知权限"))
        assertTrue(items.first { it.key == "notifications" }.state.contains("已开启"))
        assertTrue(items.first { it.key == "media" }.state.contains("点此授权"))
    }

    @Test
    fun `单项缺失时总结只提这一项`() {
        val items = PermissionReport.of(
            mediaGranted = true, notificationsGranted = false,
            batteryUnrestricted = true, locationGranted = true
        )
        val summary = PermissionReport.summary(items)
        assertTrue(summary.contains("还有 1 项"))
        assertTrue(summary.contains("通知权限"))
        assertTrue(items.first { it.key == "notifications" }.state.contains("点此开启"))
    }

    @Test
    fun `定位权限缺失会提示用于识别 Wi-Fi 的名称`() {
        val items = PermissionReport.of(true, true, true, locationGranted = false)
        val item = items.first { it.key == "location" }
        assertFalse(item.ok)
        assertTrue(item.label.contains("Wi-Fi"))
        assertTrue(item.state.contains("点此授权"))
        assertTrue(PermissionReport.summary(items).contains("定位权限"))
    }

    @Test
    fun `每项都有稳定的 key 供界面绑定`() {
        val items = PermissionReport.of(false, false, false, locationGranted = false)
        assertEquals(
            setOf("media", "notifications", "battery", "location"),
            items.map { it.key }.toSet()
        )
    }
}
