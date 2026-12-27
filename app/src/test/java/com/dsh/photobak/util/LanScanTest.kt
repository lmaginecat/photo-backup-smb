package com.dsh.photobak.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 局域网扫描纯逻辑：同网段候选地址生成与结果合并。 */
class LanScanTest {

    @Test
    fun `同网段生成 1 到 254 并排除本机`() {
        val hosts = LanScan.candidateHosts("192.168.10.23")
        assertEquals(253, hosts.size)
        assertFalse("192.168.10.23" in hosts)
        assertTrue("192.168.10.1" in hosts)
        assertTrue("192.168.10.254" in hosts)
        assertEquals("192.168.10.1", hosts.first())
        assertEquals("192.168.10.254", hosts.last())
    }

    @Test
    fun `非法地址返回空列表`() {
        assertTrue(LanScan.candidateHosts("").isEmpty())
        assertTrue(LanScan.candidateHosts("not-an-ip").isEmpty())
        assertTrue(LanScan.candidateHosts("192.168.1").isEmpty())
        assertTrue(LanScan.candidateHosts("192.168.1.256").isEmpty())
        assertTrue(LanScan.candidateHosts("192.168.1.1:445").isEmpty())
        assertTrue(LanScan.candidateHosts("192.168.1.-1").isEmpty())
    }

    @Test
    fun `合并结果 mDNS 在前 端口扫描去重并按末段排序`() {
        val merged = LanScan.mergeHosts(
            mdns = listOf("nas.local", "192.168.10.1"),
            scanned = listOf("192.168.10.20", "192.168.10.5", "192.168.10.1"),
        )
        assertEquals(listOf("nas.local", "192.168.10.1", "192.168.10.5", "192.168.10.20"), merged)
    }

    @Test
    fun `合并时清理空值与 IPv6 方括号`() {
        val merged = LanScan.mergeHosts(
            mdns = listOf("", "  ", "[fe80::1]"),
            scanned = listOf(" ", "10.0.0.2"),
        )
        assertEquals(listOf("fe80::1", "10.0.0.2"), merged)
    }

    @Test
    fun `非端口扫描结果排在数字地址之后`() {
        val merged = LanScan.mergeHosts(emptyList(), listOf("nas.local", "10.0.0.9"))
        assertEquals(listOf("10.0.0.9", "nas.local"), merged)
    }
}
