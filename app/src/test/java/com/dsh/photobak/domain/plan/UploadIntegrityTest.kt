package com.dsh.photobak.domain.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上传完整性判定：P0-1 的单测。
 * 任何"写入字节数 ≠ 本地大小"或"远端落盘大小 ≠ 本地大小"都必须判定失败。
 */
class UploadIntegrityTest {

    @Test
    fun `exact match passes`() {
        assertNull(UploadIntegrity.problem(localSize = 1024L, copied = 1024L, remoteSize = 1024L))
    }

    @Test
    fun `short write fails even if remote size matches local`() {
        val problem = UploadIntegrity.problem(localSize = 1024L, copied = 800L, remoteSize = 1024L)
        assertNotNull(problem)
        assertTrue(problem!!.contains("1024"))
        assertTrue(problem.contains("800"))
    }

    @Test
    fun `truncated remote file fails`() {
        val problem = UploadIntegrity.problem(localSize = 1024L, copied = 1024L, remoteSize = 512L)
        assertNotNull(problem)
        assertTrue(problem!!.contains("512"))
    }

    @Test
    fun `remote larger than local fails`() {
        // 远端比本地大（例如上次残留/覆盖未截断）同样不可信
        val problem = UploadIntegrity.problem(localSize = 1024L, copied = 1024L, remoteSize = 2048L)
        assertNotNull(problem)
    }

    @Test
    fun `unreadable remote size fails`() {
        val problem = UploadIntegrity.problem(localSize = 1024L, copied = 1024L, remoteSize = -1L)
        assertNotNull(problem)
        assertTrue(problem!!.contains("无法确认"))
    }

    @Test
    fun `unknown local size skips size compare but still requires remote size`() {
        assertNull(UploadIntegrity.problem(localSize = 0L, copied = 0L, remoteSize = 0L))
        assertNotNull(UploadIntegrity.problem(localSize = 0L, copied = 0L, remoteSize = -1L))
    }

    @Test
    fun `temp name is hidden same directory safe and bounded`() {
        val name = UploadIntegrity.tempName("abc123-XYZ")
        assertTrue(name.startsWith("."))
        assertTrue(name.endsWith(".part"))
        assertTrue(name.contains("abc123XYZ"))
        assertTrue(!name.contains("/") && !name.contains("\\"))
        // 不依赖原文件名长度：长文件名/超长 token 也保持短小，避免超过 SMB 名称上限
        assertTrue(UploadIntegrity.tempName("x".repeat(1000)).length <= 40)

        // 非法字符（路径分隔符等）被过滤，且不同 token 得到不同临时名
        val other = UploadIntegrity.tempName("../../etc/passwd")
        assertTrue(!other.contains("/") && !other.contains(".."))
        assertTrue(UploadIntegrity.tempName("a") != UploadIntegrity.tempName("b"))
    }

    @Test
    fun `文件 token 对同一文件稳定 内容变化时改变`() {
        val a = UploadIntegrity.fileToken("content://media/1", 100L, 1_000L)
        val b = UploadIntegrity.fileToken("content://media/1", 100L, 1_000L)
        assertEquals(a, b)
        assertEquals(16, a.length)
        assertTrue(a.all { it in "0123456789abcdef" })
        // 大小或修改时间变化（内容变了）→ token 变化，不会把旧 .part 续进新文件
        assertTrue(a != UploadIntegrity.fileToken("content://media/1", 101L, 1_000L))
        assertTrue(a != UploadIntegrity.fileToken("content://media/1", 100L, 2_000L))
        assertTrue(a != UploadIntegrity.fileToken("content://media/2", 100L, 1_000L))
    }

    @Test
    fun `只识别本应用生成的 part 临时文件名`() {
        val name = UploadIntegrity.tempName(UploadIntegrity.fileToken("uri", 1, 2))
        assertTrue(UploadIntegrity.isTempName(name))
        assertTrue(UploadIntegrity.isTempName(".photobak-abc.part"))
        assertTrue(!UploadIntegrity.isTempName("IMG_0001.jpg"))
        assertTrue(!UploadIntegrity.isTempName(".photobak-.part"))
        assertTrue(!UploadIntegrity.isTempName(".photobak-abc.part.bak"))
    }
}
