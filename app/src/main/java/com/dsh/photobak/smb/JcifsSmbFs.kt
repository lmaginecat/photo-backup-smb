package com.dsh.photobak.smb

import com.dsh.photobak.data.SmbConnection
import jcifs.CIFSContext
import jcifs.context.SingletonContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import jcifs.smb.SmbFileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * [SmbFs] 的 jcifs-ng 实现：SMB2/SMB3，禁用 SMB1。
 *
 * 所有方法都是「按 URL 构造 SmbFile 再调同名方法」的薄包装，
 * 不藏任何缓存或重试逻辑——那些在 [SmbGateway]/[SmbReader]/[SmbWriter]。
 */
class JcifsSmbFs(private val connection: SmbConnection) : SmbFs {

    init {
        configureJcifs()
    }

    private val auth: NtlmPasswordAuthenticator by lazy {
        NtlmPasswordAuthenticator(connection.domain.ifBlank { "" }, connection.user, connection.password)
    }

    /** jcifs-ng 的 SmbFile 只接受 CIFSContext，认证要挂在 context 上。 */
    private val context: CIFSContext by lazy {
        SingletonContext.getInstance().withCredentials(auth)
    }

    private fun file(url: String): SmbFile = SmbFile(url, context)

    override fun listFiles(url: String): List<SmbFsHandle>? =
        file(url).listFiles()?.map { JcifsHandle(it) }

    override fun exists(url: String): Boolean = file(url).exists()

    override fun mkdirs(url: String) {
        file(url).mkdirs()
    }

    override fun delete(url: String) {
        file(url).delete()
    }

    override fun rename(fromUrl: String, toUrl: String, replace: Boolean) {
        file(fromUrl).renameTo(file(toUrl), replace)
    }

    override fun length(url: String): Long = file(url).length()

    override fun createTime(url: String): Long = file(url).createTime()

    override fun lastModified(url: String): Long = file(url).lastModified()

    override fun setLastModified(url: String, time: Long) {
        file(url).setLastModified(time)
    }

    override fun openInput(url: String): InputStream = file(url).openInputStream()

    override fun openOutput(url: String, append: Boolean): OutputStream =
        SmbFileOutputStream(file(url), append)

    override fun diskFree(url: String): Long = file(url).getDiskFreeSpace()

    private class JcifsHandle(private val file: SmbFile) : SmbFsHandle {
        override val name: String get() = file.name
        override fun isDirectory(): Boolean = file.isDirectory
        override fun length(): Long = file.length()
        override fun createTime(): Long = file.createTime()
        override fun lastModified(): Long = file.lastModified()
        override fun delete() = file.delete()
    }

    companion object {
        /**
         * 必须在 jcifs 初始化前设置，否则会走默认（含 SMB1）协商。
         * 幂等，可重复调用（App.onCreate 也会调一次兜底）。
         */
        fun configureJcifs() {
            System.setProperty("jcifs.smb.client.enableSMB2", "true")
            System.setProperty("jcifs.smb.client.disableSMB1", "true")
            System.setProperty("jcifs.smb.client.soTimeout", "30000")
            System.setProperty("jcifs.smb.client.responseTimeout", "30000")
            System.setProperty("jcifs.smb.client.connTimeout", "20000")
            System.setProperty("jcifs.resolveOrder", "DNS")
            // 与 App.configureJcifs 保持一致：1 MiB 读写块，替代默认 64 KB。
            val bigBuffer = "1048576"
            System.setProperty("jcifs.smb.client.snd_buf_size", bigBuffer)
            System.setProperty("jcifs.smb.client.rcv_buf_size", bigBuffer)
        }
    }
}
