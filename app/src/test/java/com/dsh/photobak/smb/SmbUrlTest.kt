package com.dsh.photobak.smb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SmbFile URL 拼装规则。
 *
 * 回归点：jcifs-ng 不会对 URL 中的 `%20` 做解码，编码过的路径会变成另一个
 * 字面目录（「My Photos」→「My%20Photos」）。空格/中文必须原样保留。
 */
class SmbUrlTest {

    @Test
    fun `目录名里的空格原样保留不做百分号编码`() {
        val url = SmbUrl.dir("192.168.10.1", "sda2", "PhotoBackup/My Photos")
        assertEquals("smb://192.168.10.1/sda2/PhotoBackup/My Photos/", url)
        assertFalse(url.contains("%20"))
    }

    @Test
    fun `去掉两端斜杠与空段`() {
        assertEquals(
            "smb://192.168.10.1/sda2/PhotoBackup/Camera/",
            SmbUrl.dir("192.168.10.1", "sda2", "/PhotoBackup//Camera/"),
        )
    }

    @Test
    fun `空路径指向共享根目录`() {
        assertEquals("smb://192.168.10.1/sda2/", SmbUrl.dir("192.168.10.1", "sda2", ""))
        assertEquals("smb://192.168.10.1/sda2/", SmbUrl.dir("192.168.10.1", "sda2", " / "))
    }

    @Test
    fun `中文与括号原样保留`() {
        val url = SmbUrl.dir("nas", "share", "照片备份/2026 (1月)")
        assertEquals("smb://nas/share/照片备份/2026 (1月)/", url)
        assertFalse(url.contains("%"))
    }

    @Test
    fun `共享名去掉两端斜杠`() {
        assertEquals("smb://nas/share/", SmbUrl.share("nas", "/share/"))
        assertTrue(SmbUrl.root("nas") == "smb://nas/")
    }
}
