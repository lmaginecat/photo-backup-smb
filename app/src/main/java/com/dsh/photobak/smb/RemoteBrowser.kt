package com.dsh.photobak.smb

import com.dsh.photobak.data.SmbConnection

/**
 * 远程目录浏览（列共享 / 列目录 / 新建 / 删除空目录）：远程目录选择器的执行体。
 *
 * 从 ui 层下沉——选择器不再直接构造 [SmbClient]，只调本类的转发方法。
 * 每次操作沿用 v1 行为新建客户端实例（一次一连接，浏览页操作低频，无复用必要）。
 */
class RemoteBrowser(
    private val connection: SmbConnection,
    private val log: (String) -> Unit,
) {

    private fun client() = SmbClient(connection, log)

    fun listShares(): List<String> = client().listShares()

    fun listDirs(share: String, path: String): List<SmbEntry> = client().listDirs(share, path)

    fun createDir(share: String, path: String): String = client().createDir(share, path)

    fun deleteEmptyDir(share: String, path: String) = client().deleteEmptyDir(share, path)
}
