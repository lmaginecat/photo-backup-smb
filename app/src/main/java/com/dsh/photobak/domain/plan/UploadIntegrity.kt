package com.dsh.photobak.domain.plan

import java.security.MessageDigest

/**
 * 上传结束后的完整性校验（纯 JVM）。
 *
 * 截断的上传如果被当成成功，残缺文件会被写进增量索引并永久标记"已备份"，
 * 之后既不会补传也不会告警——相册静默缺项。因此只要发送字节数或远端落盘大小
 * 对不上，就必须按失败处理：抛异常、清理残缺文件、不写索引。
 */
object UploadIntegrity {

    /**
     * @param localSize 本地文件大小；<= 0 表示元数据缺失，跳过大小比对
     * @param copied 实际从本地读出并写出的字节数
     * @param remoteSize 远端落盘后查到的大小；< 0 表示查询失败
     * @return null 表示通过，否则为失败原因
     */
    fun problem(localSize: Long, copied: Long, remoteSize: Long): String? {
        if (localSize > 0L && copied != localSize) {
            return "上传不完整：已发送 $copied B，本地 $localSize B"
        }
        if (remoteSize < 0L) {
            return "无法确认远端文件大小"
        }
        if (localSize > 0L && remoteSize != localSize) {
            return "上传不完整：远端 $remoteSize B，本地 $localSize B"
        }
        return null
    }

    /**
     * 上传临时文件名：与目标同目录、点开头隐藏、带随机后缀。
     *
     * 上传先写临时文件，校验通过后再改名替换目标；这样 OVERWRITE / 重试失败时
     * 只清理临时文件，不会先截断甚至删掉远端已有的完好备份。
     */
    fun tempName(token: String): String {
        val safe = token.filter { it.isLetterOrDigit() }.take(16).ifBlank { "tmp" }
        return ".photobak-$safe.part"
    }

    /** 上传临时文件名的形态判定：只清理本应用产生的 `.part`，绝不动用户文件。 */
    fun isTempName(name: String): Boolean = TEMP_NAME.matches(name)

    private val TEMP_NAME = Regex("^\\.photobak-[A-Za-z0-9]{1,16}\\.part$")

    /**
     * 稳定 token：由源文件身份（URI + 大小 + 修改时间）推导，同一文件重试/续传得到同名
     * `.part`，文件内容变了（大小或修改时间变化）自然换新文件，不会把旧内容续进去。
     */
    fun fileToken(uri: String, size: Long, lastModified: Long): String =
        sha256Hex("$uri|$size|$lastModified").take(16)

    fun sha256Hex(text: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append("0123456789abcdef"[v ushr 4])
            out.append("0123456789abcdef"[v and 0x0F])
        }
        return out.toString()
    }
}
