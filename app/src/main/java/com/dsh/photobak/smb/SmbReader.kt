package com.dsh.photobak.smb

import com.dsh.photobak.domain.path.RemotePath
import com.dsh.photobak.domain.plan.UploadIntegrity
import com.dsh.photobak.util.BackupVerify
import com.dsh.photobak.util.DirListing
import java.security.MessageDigest
import java.util.Locale

/**
 * SMB 读路径：共享/目录列举、递归扫描、远端读回摘要、可用空间查询。
 * 只读不写；连接、URL 与缓存由 [SmbGateway] 提供。
 */
class SmbReader(private val gateway: SmbGateway) {

    private val fs get() = gateway.fs
    private val log get() = gateway.log

    /** 列出共享内某个目录下的子目录（不含文件）。path 为空表示共享根。 */
    fun listDirs(share: String, path: String): List<SmbEntry> {
        val files = fs.listFiles(gateway.dirUrl(share, path)) ?: return emptyList()
        return files.mapNotNull { entry ->
            val isDir = runCatching { entry.isDirectory() }.getOrDefault(false)
            if (!isDir) return@mapNotNull null
            val name = entry.name.trim().trim('/')
            if (name.isBlank() || name == "." || name == "..") null else SmbEntry(name, true)
        }.sortedBy { it.name.lowercase() }
    }

    fun dirExists(share: String, path: String): Boolean =
        runCatching { fs.exists(gateway.dirUrl(share, path)) }.getOrDefault(false)

    /**
     * 共享内某个相对路径是否存在（不吞异常：连接/权限失败向上抛，
     * 调用方要区分「确实不存在」和「查不了」，后者不能当作已删除）。
     */
    fun exists(share: String, path: String): Boolean {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) return false
        return fs.exists(gateway.dirUrl(share, clean))
    }

    /** 目录内是否有任何条目（文件或子目录）。 */
    fun isDirEmpty(share: String, path: String): Boolean {
        val files = fs.listFiles(gateway.dirUrl(share, path)) ?: return true
        return files.none {
            val name = it.name.trim().trim('/')
            name.isNotBlank() && name != "." && name != ".."
        }
    }

    /**
     * 列出目录下的文件名（不含子目录，不含 `.`/`..`）。
     *
     * 给增量索引的远端校验用：索引说"传过了"，这里确认远端还在不在。
     * 目录不存在与读取失败必须分开——前者要补传，后者只能沿用旧判断。
     */
    fun listFileNames(share: String, path: String): DirListing {
        val url = gateway.dirUrl(share, path)
        val exists = runCatching { fs.exists(url) }.getOrElse {
            log("远端目录探测失败：$url ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
            return DirListing.Unknown
        }
        if (!exists) return DirListing.Missing

        val entries = runCatching { fs.listFiles(url) }.getOrElse {
            log("远端目录列出失败：$url ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
            return DirListing.Unknown
        } ?: return DirListing.Found(emptySet())

        return DirListing.Found(
            entries.mapNotNull { entry ->
                val name = entry.name.trim().trim('/')
                when {
                    name.isBlank() || name == "." || name == ".." -> null
                    runCatching { entry.isDirectory() }.getOrDefault(false) -> null
                    else -> name
                }
            }.toSet()
        )
    }

    /**
     * 递归列出 [root] 下的所有文件（含大小与两个时间戳），供跨目录去重使用。
     *
     * 去重的范围是「任务目标目录的上一级」，这个目录可能是整个共享根，所以
     * 必须带上限：深度 [maxDepth]、文件数 [maxFiles]。撞上限时 [RemoteScan.truncated]
     * 为真，调用方要把它写进日志——静默截断等于骗用户"没有重复"。
     *
     * 单个目录读不出来只记一笔失败数，不中断整轮：去重本来就不该阻断备份。
     */
    fun scanFiles(
        share: String,
        root: String,
        maxDepth: Int = 8,
        maxFiles: Int = 20_000,
    ): RemoteScan {
        val files = ArrayList<RemoteFile>()
        val visited = HashSet<String>()
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.addLast(root.trim().trim('/') to 0)
        var dirs = 0
        var failed = 0
        var truncated = false

        while (queue.isNotEmpty()) {
            if (files.size >= maxFiles) {
                truncated = true
                break
            }
            val (path, depth) = queue.removeFirst()
            if (!visited.add(path.lowercase(Locale.US))) continue

            val children = runCatching {
                val url = gateway.dirUrl(share, path)
                if (fs.exists(url)) fs.listFiles(url) else null
            }.onFailure {
                log("去重扫描失败：$path ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
            }.getOrNull()

            if (children == null) {
                failed++
                continue
            }
            dirs++

            for (child in children) {
                val name = child.name.trim().trim('/')
                if (name.isBlank() || name == "." || name == "..") continue

                val isDir = runCatching { child.isDirectory() }.getOrDefault(false)
                if (isDir) {
                    if (depth < maxDepth && !skipDir(name)) {
                        queue.addLast(RemotePath.join(path, name) to depth + 1)
                    }
                    continue
                }
                if (files.size >= maxFiles) {
                    truncated = true
                    break
                }
                // 隐藏文件（含本应用的 `.photobak-xxxx.part` 临时文件）不参与去重
                if (name.startsWith(".") || name.startsWith("$") || name.startsWith("@")) continue
                files += RemoteFile(
                    path = RemotePath.join(path, name),
                    size = runCatching { child.length() }.getOrDefault(-1L),
                    createdAt = runCatching { child.createTime() }.getOrDefault(0L),
                    modifiedAt = runCatching { child.lastModified() }.getOrDefault(0L),
                )
            }
        }
        return RemoteScan(files, dirs, failed, truncated)
    }

    /**
     * 共享所在卷的剩余字节数。服务器不提供（返回 0）或查询失败返回 null——
     * 调用方据此跳过空间预检，绝不把「查不到」当成「空间不足」。
     */
    fun availableBytes(share: String): Long? {
        val free = runCatching { fs.diskFree(gateway.shareUrl(share)) }.getOrNull() ?: return null
        return free.takeIf { it > 0L }
    }

    /**
     * 列出目录下文件的「名称小写 → 字节数」，供「校验备份」快速模式比对名称+大小。
     * 目录不存在 → [BackupVerify.DirSizes.Missing]；读取失败 → Unknown。
     */
    fun listFileSizes(share: String, path: String): BackupVerify.DirSizes {
        val url = gateway.dirUrl(share, path)
        val exists = runCatching { fs.exists(url) }.getOrElse {
            log("远端目录探测失败：$url ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
            return BackupVerify.DirSizes.Unknown
        }
        if (!exists) return BackupVerify.DirSizes.Missing

        val entries = runCatching { fs.listFiles(url) }.getOrElse {
            log("远端目录列出失败：$url ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
            return BackupVerify.DirSizes.Unknown
        } ?: return BackupVerify.DirSizes.Found(emptyMap())

        val sizes = HashMap<String, Long>()
        for (entry in entries) {
            val name = entry.name.trim().trim('/')
            if (name.isBlank() || name == "." || name == "..") continue
            if (runCatching { entry.isDirectory() }.getOrDefault(false)) continue
            val size = runCatching { entry.length() }.getOrDefault(-1L)
            sizes[name.lowercase(Locale.US)] = size
        }
        return BackupVerify.DirSizes.Found(sizes)
    }

    /**
     * 读回远端文件计算 SHA-256（「校验备份」完整模式）。
     * 文件不存在返回 null；读取/权限异常向上抛，由调用方记为无法读取。
     */
    fun digest(share: String, path: String): RemoteDigest? {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) return null
        val url = gateway.dirUrl(share, clean)
        if (!fs.exists(url)) return null
        val md = MessageDigest.getInstance("SHA-256")
        var size = 0L
        fs.openInput(url).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
                size += read
            }
        }
        return RemoteDigest(size, UploadIntegrity.hex(md.digest()))
    }

    /** 回收站、缩略图缓存这类目录不参与去重。 */
    private fun skipDir(name: String): Boolean {
        if (name.startsWith(".") || name.startsWith("$") || name.startsWith("@")) return true
        return name.lowercase(Locale.US) in SKIP_DIRS
    }

    private companion object {
        /** 各类 NAS 的系统目录：回收站、缩略图、快照。去重时一律跳过。 */
        val SKIP_DIRS = setOf(
            "\$recycle.bin", "system volume information", "lost+found",
            "@eadir", "#recycle", "#snapshot", ".snapshot", ".trash", ".trashes",
        )
    }
}
