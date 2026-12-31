package com.dsh.photobak.smb

import com.dsh.photobak.data.SmbConnection

/**
 * SMB 连接探测：首页「测试连接 / 检测共享」按钮的实际执行体。
 *
 * 从 MainActivity 下沉到 smb 包——ui 层不再直接构造 [SmbClient]，
 * 只调这里的方法；错误转换与日志格式沿用 SmbErrors / 注入的 log 回调。
 */
class SmbProber(private val log: (String) -> Unit) {

    /** 测试连接：列出共享并解析实际使用的共享名，返回展示给用户的成功文案。 */
    fun testConnection(connection: SmbConnection): String {
        val client = SmbClient(connection, log)
        val shares = client.listShares()
        val share = client.resolveShare()
        return "连接成功\n共享列表：${shares.joinToString(", ")}\n当前使用：$share"
    }

    /** 只列出共享名（「检测共享」按钮用）。 */
    fun listShares(connection: SmbConnection): List<String> =
        SmbClient(connection, log).listShares()
}
