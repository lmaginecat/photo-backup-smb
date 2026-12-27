package com.dsh.photobak.data

/**
 * SMB 连接信息。全局共用一份，多个备份配置文件引用同一台服务器/账号。
 * 持久化密码由 [ConfigStore] 使用 Android Keystore 加密保存（密文），
 * 内存中的明文只在当前进程内使用，不写入日志、历史或导出文件。
 */
data class SmbConnection(
    val host: String = "192.168.1.1",
    val share: String = "share",
    val user: String = "user",
    val password: String = "",
    val domain: String = "",
) {
    val isValid: Boolean
        get() = host.isNotBlank() && share.isNotBlank() && user.isNotBlank()

    /** Windows 风格的目标路径，用于展示与历史记录。 */
    fun uncPath(remoteDir: String): String {
        val base = "\\\\$host\\$share"
        val dir = remoteDir.trim('/').replace('/', '\\')
        return if (dir.isBlank()) base else "$base\\$dir"
    }
}
