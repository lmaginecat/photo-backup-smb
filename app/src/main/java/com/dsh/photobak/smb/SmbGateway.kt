package com.dsh.photobak.smb

import com.dsh.photobak.data.SmbConnection
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * SMB 连接与缓存层：URL 构造、共享解析、目录存在性缓存、目录快照与并行预占锁。
 *
 * 共享名漂移：部分路由器/NAS 固件直接用 Linux 设备挂载名做共享名（sda2 → sdb2），
 * 重启后可能变化。resolveShare() 先试配置值，失败则枚举根共享，
 * 用 ^sd[a-z]\d+$ 匹配自动切换。
 *
 * 缓存生命周期 = 一个 gateway 实例 = 一轮任务/一次校验。
 */
class SmbGateway(
    val connection: SmbConnection,
    val fs: SmbFs = JcifsSmbFs(connection),
    val log: (String) -> Unit,
) {

    /** 本轮已确认存在的目录（`share|dir` 小写），省掉每文件一次 `exists()` 往返。 */
    private val ensuredDirs = ConcurrentHashMap.newKeySet<String>()

    /**
     * 目录快照：`share|dir` 小写 →（小写文件名 → 字节数）。
     * 值为 -1 表示条目存在但大小读不到。上传成功后增量维护；失败时回滚预占。
     */
    private val dirSnapshots = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()

    /** 并行上传时保护「判定同名 + 预占文件名」的原子性。 */
    private val reserveLock = Any()

    fun rootUrl(): String = SmbUrl.root(connection.host)

    fun shareUrl(share: String): String = SmbUrl.share(connection.host, share)

    // jcifs-ng 不解码 URL 里的 %xx，路径必须保留原样（空格不能编码成 %20）。
    fun dirUrl(share: String, path: String): String = SmbUrl.dir(connection.host, share, path)

    /** 目录下某个文件的 URL：对应原 `SmbFile(parent, name)`（不补尾斜杠）。 */
    fun childUrl(share: String, dir: String, name: String): String = dirUrl(share, dir) + name

    fun dirKey(share: String, dir: String): String =
        share.lowercase(Locale.US) + "|" + dir.trim('/').lowercase(Locale.US)

    fun <T> withReserveLock(block: () -> T): T = synchronized(reserveLock) { block() }

    fun listShares(): List<String> {
        val files = fs.listFiles(rootUrl()) ?: return emptyList()
        return files
            .map { it.name.trim('/') }
            .filter { it.isNotBlank() }
            .sorted()
    }

    /**
     * 返回可用的共享名。配置值不可用时自动匹配 sdX# 形态的共享。
     */
    fun resolveShare(): String {
        val configured = connection.share.trim('/')
        if (configured.isNotBlank() && shareAvailable(configured)) return configured

        val shares = runCatching { listShares() }.getOrElse { emptyList() }
        val auto = shares.firstOrNull {
            Regex("^sd[a-z]\\d+$", RegexOption.IGNORE_CASE).matches(it)
        }
        if (auto != null) {
            log("共享 $configured 不可用，自动切换为 $auto")
            return auto
        }
        if (shares.isNotEmpty()) {
            throw IOException("共享 $configured 不存在，可用：${shares.joinToString()}")
        }
        throw IOException("无法连接 \\\\${connection.host}\\$configured")
    }

    private fun shareAvailable(share: String): Boolean =
        runCatching { fs.exists(shareUrl(share)) }.getOrDefault(false)

    /**
     * 取（必要时创建并列出）目标目录快照。
     * 列不出目录（权限/网络异常）返回 null，调用方退化为逐个文件直接探测。
     */
    fun snapshot(share: String, dir: String): ConcurrentHashMap<String, Long>? {
        val key = dirKey(share, dir)
        dirSnapshots[key]?.let { return it }
        val url = dirUrl(share, dir)
        val exists = runCatching { fs.exists(url) }.getOrNull() ?: return null
        if (!exists) {
            runCatching { fs.mkdirs(url) }
                .onFailure { log("创建远端目录失败：${dir.trim('/')} ${it.message}") }
        }
        val children = runCatching { fs.listFiles(url) }.getOrNull() ?: return null
        val map = ConcurrentHashMap<String, Long>()
        for (child in children) {
            val name = child.name.trim().trim('/')
            if (name.isBlank() || name == "." || name == "..") continue
            if (runCatching { child.isDirectory() }.getOrDefault(false)) continue
            map[name.lowercase(Locale.US)] = runCatching { child.length() }.getOrDefault(-1L)
        }
        ensuredDirs.add(key)
        // 并行上传可能有两个线程同时为同一目录建快照：先到者为准，
        // 后到者不能覆盖（先到者的快照可能已记录了刚上传成功的文件）
        val prior = dirSnapshots.putIfAbsent(key, map)
        return prior ?: map
    }

    /** 创建目录（支持多级）；同一轮内已确认存在的目录不再重复探测。 */
    fun ensureDir(share: String, relativePath: String) {
        val key = dirKey(share, relativePath)
        if (ensuredDirs.contains(key)) return
        val url = dirUrl(share, relativePath)
        if (!fs.exists(url)) fs.mkdirs(url)
        ensuredDirs.add(key)
    }

    /** 目录是否已在本轮确认存在（测试/诊断用）。 */
    internal fun isDirEnsured(share: String, dir: String): Boolean = ensuredDirs.contains(dirKey(share, dir))
}
