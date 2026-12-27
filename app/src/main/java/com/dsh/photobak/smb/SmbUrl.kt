package com.dsh.photobak.smb

/**
 * jcifs-ng 的 SmbFile URL 规则：URL 路径按**原样**发给服务器，不做百分号解码。
 *
 * 所以这里绝不能做 URL 编码：把空格编码成 `%20` 会被当成另一个字面名为
 * `My%20Photos` 的目录，而不是 `My Photos`（真机踩过的坑）。
 * 空格、中文、括号等直接写入 URL；也只去掉路径两端的 `/` 与空段。
 */
object SmbUrl {

    fun root(host: String): String = "smb://$host/"

    fun share(host: String, share: String): String {
        val clean = share.trim('/')
        return if (clean.isBlank()) root(host) else "${root(host)}$clean/"
    }

    fun dir(host: String, share: String, path: String): String {
        val base = share(host, share)
        val clean = path.split('/').filter { it.isNotBlank() }.joinToString("/")
        return if (clean.isEmpty()) base else "$base$clean/"
    }
}
