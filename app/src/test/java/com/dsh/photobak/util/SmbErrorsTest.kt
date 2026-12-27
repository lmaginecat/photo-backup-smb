package com.dsh.photobak.util

import jcifs.smb.NtStatus
import jcifs.smb.SmbException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/** SMB / 网络异常 → 固定错误码 + 人话 + 建议动作。 */
class SmbErrorsTest {

    @Test
    fun `认证类状态映射为 Err-02`() {
        val friendly = SmbErrors.describe(SmbException(NtStatus.NT_STATUS_LOGON_FAILURE, true))
        assertEquals("Err-02", friendly.code)
        assertTrue(friendly.text.contains("用户名或密码"))
        assertTrue(friendly.suggestion.contains("重新保存连接"))
    }

    @Test
    fun `共享名不对映射为 Err-03`() {
        val friendly = SmbErrors.describe(SmbException(NtStatus.NT_STATUS_BAD_NETWORK_NAME, true))
        assertEquals("Err-03", friendly.code)
        assertTrue(friendly.suggestion.contains("检测共享名"))
    }

    @Test
    fun `权限不足映射为 Err-04`() {
        assertEquals("Err-04", SmbErrors.describe(SmbException(NtStatus.NT_STATUS_ACCESS_DENIED, true)).code)
    }

    @Test
    fun `磁盘满映射为 Err-05`() {
        val friendly = SmbErrors.describe(SmbException(NtStatus.NT_STATUS_DISK_FULL, true))
        assertEquals("Err-05", friendly.code)
        assertTrue(friendly.title.contains("空间不足"))
    }

    @Test
    fun `文件被占用映射为 Err-09`() {
        assertEquals("Err-09", SmbErrors.describe(SmbException(NtStatus.NT_STATUS_SHARING_VIOLATION, true)).code)
    }

    @Test
    fun `超时异常映射为 Err-06`() {
        val friendly = SmbErrors.describe(SocketTimeoutException("Read timed out"))
        assertEquals("Err-06", friendly.code)
        assertTrue(friendly.title.contains("超时"))
    }

    @Test
    fun `连接被拒绝映射为 Err-01`() {
        val friendly = SmbErrors.describe(ConnectException("Connection refused"))
        assertEquals("Err-01", friendly.code)
        assertTrue(friendly.suggestion.contains("扫描局域网"))
    }

    @Test
    fun `传输停滞映射为 Err-08`() {
        val friendly = SmbErrors.describe(IOException("传输停滞：超过 60 秒没有进展，已中止当前文件"))
        assertEquals("Err-08", friendly.code)
        assertTrue(friendly.title.contains("传输停滞"))
    }

    @Test
    fun `业务层中文 IOException 原样保留并归类 Err-03`() {
        val friendly = SmbErrors.describe(IOException("共享 sda2 不存在，可用：sdb2"))
        assertEquals("Err-03", friendly.code)
        assertTrue(friendly.suggestion.contains("检测共享名"))
    }

    @Test
    fun `未知异常归 Err-99 并保留原始摘要`() {
        val friendly = SmbErrors.describe(IllegalStateException("boom"))
        assertEquals("Err-99", friendly.code)
        assertTrue(friendly.title.contains("传输失败"))
        assertTrue(friendly.withDetail.contains("IllegalStateException"))
    }

    @Test
    fun `嵌套异常能从 cause 链里找到状态码`() {
        val wrapped = IOException("wrapper", SmbException(NtStatus.NT_STATUS_BAD_NETWORK_NAME, true))
        assertEquals("Err-03", SmbErrors.describe(wrapped).code)
    }

    @Test
    fun `消息里的十六进制 NT_STATUS 也能兜底识别`() {
        val friendly = SmbErrors.describe(IOException("jcifs error 0xC000006D"))
        assertEquals("Err-02", friendly.code)
    }
}
