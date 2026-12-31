package com.dsh.photobak.smb

import java.io.InputStream
import java.io.OutputStream

/**
 * 远端目录里的一个子项（对应 jcifs 的 `SmbFile` 子对象），属性按需读取：
 * 单条属性读失败由调用方用 `runCatching` 决定默认值，与拆分前一致。
 */
interface SmbFsHandle {
    val name: String
    fun isDirectory(): Boolean
    fun length(): Long
    fun createTime(): Long
    fun lastModified(): Long
    fun delete()
}

/**
 * SMB 文件系统原语：把 jcifs 的 `SmbFile` 调用收在一层薄接口后面。
 *
 * 入参都是完整 URL（由 [SmbGateway] 用 [SmbUrl] 拼出），保证拆包后发给
 * jcifs 的 URL 与原来逐字符一致。生产实现是 [JcifsSmbFs]，测试用内存替身。
 */
interface SmbFs {
    /** 列目录；目录读不出来时抛异常（jcifs 语义）。 */
    fun listFiles(url: String): List<SmbFsHandle>?

    fun exists(url: String): Boolean
    fun mkdirs(url: String)
    fun delete(url: String)

    /** 同共享内改名；[replace] 为真时原子替换已存在的目标。 */
    fun rename(fromUrl: String, toUrl: String, replace: Boolean)

    fun length(url: String): Long
    fun createTime(url: String): Long
    fun lastModified(url: String): Long
    fun setLastModified(url: String, time: Long)
    fun openInput(url: String): InputStream

    /** [append] 为真时从已有内容末尾续写（断点续传）。 */
    fun openOutput(url: String, append: Boolean): OutputStream

    /** 共享所在卷剩余字节数；服务器不提供时返回 0。 */
    fun diskFree(url: String): Long
}
