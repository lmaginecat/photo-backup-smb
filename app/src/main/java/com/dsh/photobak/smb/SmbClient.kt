package com.dsh.photobak.smb

import android.content.ContentResolver
import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.Layout
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.data.SourceFile
import com.dsh.photobak.domain.path.RemotePath
import com.dsh.photobak.domain.plan.ConflictDecision
import com.dsh.photobak.domain.plan.ConflictResolution
import com.dsh.photobak.domain.plan.StallGuard
import com.dsh.photobak.domain.plan.UploadIntegrity
import com.dsh.photobak.util.BackupVerify
import com.dsh.photobak.util.DirListing
import com.dsh.photobak.util.Formats
import com.dsh.photobak.util.LogBus
import jcifs.CIFSContext
import jcifs.context.SingletonContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import jcifs.smb.SmbFileOutputStream
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 远程目录浏览用的条目。 */
data class SmbEntry(
    val name: String,
    val isDirectory: Boolean,
)

/** 递归扫描到的一个远端文件，字段刚好够做去重判定。 */
data class RemoteFile(
    /** 相对共享根的完整路径，例如 `PhotoBackup/Camera/IMG_0001.jpg`。 */
    val path: String,
    val size: Long,
    /** 远端创建时间；服务器不提供时为 0。 */
    val createdAt: Long,
    val modifiedAt: Long,
)

/** 递归扫描结果。截断时必须显式告知，否则用户会以为"没有重复"。 */
data class RemoteScan(
    val files: List<RemoteFile>,
    val dirs: Int,
    val failedDirs: Int,
    val truncated: Boolean,
)

/** 单文件上传结果。跳过也是一种正常结果，不是异常。 */
data class UploadResult(
    val action: FileAction,
    val remotePath: String,
    val message: String = "",
    /** 本次上传边传边算出的内容 SHA-256（小写十六进制）；跳过/失败时为 null。 */
    val sha256: String? = null,
    /** 本次从远端已有 `.part` 续传的起始字节数；0 表示从头上传。 */
    val resumedFrom: Long = 0L,
)

/** 远端读回校验结果：字节数 + SHA-256。 */
data class RemoteDigest(
    val size: Long,
    val sha256: String,
)

/**
 * jcifs-ng 封装：SMB2/SMB3，禁用 SMB1。
 *
 * 共享名漂移：部分路由器/NAS 固件直接用 Linux 设备挂载名做共享名（sda2 → sdb2），
 * 重启后可能变化。resolveShare() 会先试配置值，失败则枚举根共享，
 * 用 ^sd[a-z]\d+$ 匹配自动切换。
 */
class SmbClient(private val connection: SmbConnection) {

    init {
        // 必须在 jcifs 初始化前设置，否则会走默认（含 SMB1）协商
        System.setProperty("jcifs.smb.client.enableSMB2", "true")
        System.setProperty("jcifs.smb.client.disableSMB1", "true")
        System.setProperty("jcifs.smb.client.soTimeout", "30000")
        System.setProperty("jcifs.smb.client.responseTimeout", "30000")
        System.setProperty("jcifs.smb.client.connTimeout", "20000")
        System.setProperty("jcifs.resolveOrder", "DNS")
        // 与 App.configureJcifs 保持一致：1 MiB 读写块，替代默认 64 KB。
        // 这里是兜底（正常路径 App.onCreate 已先设置），确保任何入口下都生效。
        val bigBuffer = "1048576"
        System.setProperty("jcifs.smb.client.snd_buf_size", bigBuffer)
        System.setProperty("jcifs.smb.client.rcv_buf_size", bigBuffer)
    }

    private val auth: NtlmPasswordAuthenticator by lazy {
        NtlmPasswordAuthenticator(connection.domain.ifBlank { "" }, connection.user, connection.password)
    }

    /** jcifs-ng 的 SmbFile 只接受 CIFSContext，认证要挂在 context 上。 */
    private val cifsContext: CIFSContext by lazy {
        SingletonContext.getInstance().withCredentials(auth)
    }

    /**
     * 本轮已确认存在的目录（`share|dir` 小写）。上传时每个文件都要落到目标目录，
     * 不缓存的话每个文件都要一次 `dir.exists()` 往返（Wi-Fi 下一个来回 10~20 ms）。
     * 生命周期 = 一个 SmbClient 实例 = 一轮任务/一次校验。
     */
    private val ensuredDirs = ConcurrentHashMap.newKeySet<String>()

    /**
     * 目录快照：`share|dir` 小写 →（小写文件名 → 字节数）。
     *
     * 同名策略判定与 `.part` 续传探测都改查快照，把「每文件 2~3 次 stat」
     * 换成「每目录 1 次列目录」。值为 -1 表示条目存在但大小读不到。
     * 上传成功后增量维护；失败时回滚预占的文件名。
     */
    private val dirSnapshots = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()

    /** 并行上传时保护「判定同名 + 预占文件名」的原子性，避免两路选中同一个名字。 */
    private val reserveLock = Any()

    private fun dirKey(share: String, dir: String): String =
        share.lowercase(Locale.US) + "|" + dir.trim('/').lowercase(Locale.US)

    /**
     * 取（必要时创建并列出）目标目录快照。
     * 列不出目录（权限/网络异常）返回 null，调用方退化为逐个文件直接探测。
     */
    private fun snapshot(share: String, dir: String): ConcurrentHashMap<String, Long>? {
        val key = dirKey(share, dir)
        dirSnapshots[key]?.let { return it }
        val smbDir = SmbFile(dirUrl(share, dir), cifsContext)
        val exists = runCatching { smbDir.exists() }.getOrNull() ?: return null
        if (!exists) {
            runCatching { smbDir.mkdirs() }
                .onFailure { LogBus.log("创建远端目录失败：${dir.trim('/')} ${it.message}") }
        }
        val children = runCatching { smbDir.listFiles() }.getOrNull() ?: return null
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

    private fun rootUrl(): String = SmbUrl.root(connection.host)

    private fun shareUrl(share: String): String = SmbUrl.share(connection.host, share)

    // jcifs-ng 不解码 URL 里的 %xx，路径必须保留原样（空格不能编码成 %20）。
    private fun dirUrl(share: String, path: String): String =
        SmbUrl.dir(connection.host, share, path)

    fun listShares(): List<String> {
        val root = SmbFile(rootUrl(), cifsContext)
        val files = root.listFiles() ?: return emptyList()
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
            LogBus.log("共享 $configured 不可用，自动切换为 $auto")
            return auto
        }
        if (shares.isNotEmpty()) {
            throw IOException("共享 $configured 不存在，可用：${shares.joinToString()}")
        }
        throw IOException("无法连接 \\\\${connection.host}\\$configured")
    }

    private fun shareAvailable(share: String): Boolean =
        runCatching { SmbFile(shareUrl(share), cifsContext).exists() }.getOrDefault(false)

    /** 列出共享内某个目录下的子目录（不含文件）。path 为空表示共享根。 */
    fun listDirs(share: String, path: String): List<SmbEntry> {
        val dir = SmbFile(dirUrl(share, path), cifsContext)
        val files = dir.listFiles() ?: return emptyList()
        return files.mapNotNull { entry ->
            val isDir = runCatching { entry.isDirectory() }.getOrDefault(false)
            if (!isDir) return@mapNotNull null
            val name = entry.name.trim().trim('/')
            if (name.isBlank() || name == "." || name == "..") null else SmbEntry(name, true)
        }.sortedBy { it.name.lowercase() }
    }

    fun dirExists(share: String, path: String): Boolean =
        runCatching { SmbFile(dirUrl(share, path), cifsContext).exists() }.getOrDefault(false)

    /**
     * 共享内某个相对路径是否存在（不吞异常：连接/权限失败向上抛，
     * 调用方要区分「确实不存在」和「查不了」，后者不能当作已删除）。
     */
    fun exists(share: String, path: String): Boolean {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) return false
        return SmbFile(dirUrl(share, clean), cifsContext).exists()
    }

    /** 目录内是否有任何条目（文件或子目录）。 */
    fun isDirEmpty(share: String, path: String): Boolean {
        val dir = SmbFile(dirUrl(share, path), cifsContext)
        val files = dir.listFiles() ?: return true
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
        val url = dirUrl(share, path)
        val dir = SmbFile(url, cifsContext)
        val exists = runCatching { dir.exists() }.getOrElse {
            LogBus.log("远端目录探测失败：$url ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
            return DirListing.Unknown
        }
        if (!exists) return DirListing.Missing

        val entries = runCatching { dir.listFiles() }.getOrElse {
            LogBus.log("远端目录列出失败：$url ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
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

            val dir = SmbFile(dirUrl(share, path), cifsContext)
            val children = runCatching {
                if (dir.exists()) dir.listFiles() else null
            }.onFailure {
                LogBus.log("去重扫描失败：$path ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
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
     * 删除远端单个文件。路径相对共享根。
     *
     * 只用于去重清理已经比对过的重复副本；调用方负责保证路径来自扫描结果，
     * 这里额外拦一道空路径，避免拼出共享根本身。
     */
    fun deleteFile(share: String, path: String) {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) throw IOException("路径为空")
        val parentPath = clean.substringBeforeLast('/', "")
        val name = clean.substringAfterLast('/')
        val parent = SmbFile(dirUrl(share, parentPath), cifsContext)
        // SmbFile(parent, name) 内部会做相对路径编码，这里传原始名
        val target = SmbFile(parent, name)
        if (!target.exists()) return
        target.delete()
        if (runCatching { target.exists() }.getOrDefault(false)) {
            throw IOException("删除失败，可能没有权限")
        }
    }

    /**
     * 同共享内移动文件（SMB2 服务端原子改名，不经过手机流量）。
     * 目标父目录不存在时自动创建；移动后复核源已消失、目标已存在，否则报错。
     * 去重回收站用它把重复副本归档到 `.photobak-recycle/<日期>/...`。
     */
    fun moveFile(share: String, fromPath: String, toPath: String) {
        val from = fromPath.trim().trim('/')
        val to = toPath.trim().trim('/')
        if (from.isBlank() || to.isBlank()) throw IOException("路径为空")
        if (from.equals(to, ignoreCase = true)) throw IOException("源与目标相同")

        val source = SmbFile(
            SmbFile(dirUrl(share, from.substringBeforeLast('/', "")), cifsContext),
            from.substringAfterLast('/')
        )
        if (!source.exists()) throw IOException("源文件不存在：$from")

        val toParentPath = to.substringBeforeLast('/', "")
        val destDir = SmbFile(dirUrl(share, toParentPath), cifsContext)
        if (!destDir.exists()) destDir.mkdirs()
        val dest = SmbFile(destDir, to.substringAfterLast('/'))

        source.renameTo(dest, false)
        // 用新实例复核，避免旧 SmbFile 的属性缓存给出改名前的 exists 结果
        val sourceCheck = SmbFile(dirUrl(share, from), cifsContext)
        val destCheck = SmbFile(dirUrl(share, to), cifsContext)
        val sourceGone = !runCatching { sourceCheck.exists() }.getOrDefault(true)
        val destThere = runCatching { destCheck.exists() }.getOrDefault(false)
        if (!sourceGone || !destThere) throw IOException("移动失败，可能没有权限：$from")
    }

    /**
     * 递归删除目录及其全部内容。仅用于回收站过期清理，调用方必须先用
     * [com.dsh.photobak.util.RecycleBin.isOwnedPath] 限定范围。
     */
    fun deleteTree(share: String, path: String) {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) throw IOException("不能删除共享根目录")
        val dir = SmbFile(dirUrl(share, clean), cifsContext)
        if (!dir.exists()) return
        val children = dir.listFiles() ?: emptyArray()
        for (child in children) {
            val name = child.name.trim().trim('/')
            if (name.isBlank() || name == "." || name == "..") continue
            val childPath = RemotePath.join(clean, name)
            if (runCatching { child.isDirectory() }.getOrDefault(false)) {
                deleteTree(share, childPath)
            } else {
                child.delete()
            }
        }
        dir.delete()
        if (runCatching { dir.exists() }.getOrDefault(false)) {
            throw IOException("目录删除失败：$clean")
        }
    }

    /**
     * 共享所在卷的剩余字节数。服务器不提供（返回 0）或查询失败返回 null——
     * 调用方据此跳过空间预检，绝不把「查不到」当成「空间不足」。
     */
    fun availableBytes(share: String): Long? {
        val free = runCatching {
            SmbFile(shareUrl(share), cifsContext).getDiskFreeSpace()
        }.getOrNull() ?: return null
        return free.takeIf { it > 0L }
    }

    /**
     * 列出目录下文件的「名称小写 → 字节数」，供「校验备份」快速模式比对名称+大小。
     * 目录不存在 → [BackupVerify.DirSizes.Missing]；读取失败 → Unknown。
     */
    fun listFileSizes(share: String, path: String): BackupVerify.DirSizes {
        val url = dirUrl(share, path)
        val dir = SmbFile(url, cifsContext)
        val exists = runCatching { dir.exists() }.getOrElse {
            LogBus.log("远端目录探测失败：$url ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
            return BackupVerify.DirSizes.Unknown
        }
        if (!exists) return BackupVerify.DirSizes.Missing

        val entries = runCatching { dir.listFiles() }.getOrElse {
            LogBus.log("远端目录列出失败：$url ${it.javaClass.simpleName} ${it.message ?: ""}".trim())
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
        val file = SmbFile(dirUrl(share, clean), cifsContext)
        if (!file.exists()) return null
        val md = MessageDigest.getInstance("SHA-256")
        var size = 0L
        file.openInputStream().use { input ->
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

    /**
     * 清理目录内超过 [maxAgeMs] 的残留 `.part` 临时文件（上次上传失败/中止留下的）。
     * 只删除名字符合本应用临时文件格式且修改时间明确的文件；返回删除数。
     */
    fun cleanupStaleParts(
        share: String,
        dir: String,
        maxAgeMs: Long,
        now: Long = System.currentTimeMillis(),
    ): Int {
        val clean = dir.trim().trim('/')
        val smbDir = SmbFile(dirUrl(share, clean), cifsContext)
        if (!runCatching { smbDir.exists() }.getOrDefault(false)) return 0
        val children = runCatching { smbDir.listFiles() }.getOrNull() ?: return 0
        var removed = 0
        for (child in children) {
            val name = child.name.trim().trim('/')
            if (!UploadIntegrity.isTempName(name)) continue
            val modified = runCatching { child.lastModified() }.getOrDefault(0L)
            // 时间戳读不到时宁可留着，避免误删正在续传的临时文件
            if (modified <= 0L || now - modified < maxAgeMs) continue
            if (runCatching { child.delete() }.isSuccess) removed++
        }
        return removed
    }

    /** 回收站、缩略图缓存这类目录不参与去重。 */
    private fun skipDir(name: String): Boolean {
        if (name.startsWith(".") || name.startsWith("$") || name.startsWith("@")) return true
        return name.lowercase(Locale.US) in SKIP_DIRS
    }

    /** 只允许删除空目录，避免误删已有备份。 */
    fun deleteEmptyDir(share: String, path: String) {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) throw IOException("不能删除共享根目录")
        if (!dirExists(share, clean)) throw IOException("目录不存在")
        if (!isDirEmpty(share, clean)) throw IOException("目录非空，请先清理内容")
        val dir = SmbFile(dirUrl(share, clean), cifsContext)
        // jcifs-ng 的 delete() 返回 void，删除后自行复查
        dir.delete()
        if (runCatching { dir.exists() }.getOrDefault(false)) {
            throw IOException("删除失败，可能没有权限")
        }
    }

    /** 创建目录（支持多级），返回规范化后的相对路径。 */
    fun createDir(share: String, path: String): String {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) throw IOException("目录名不能为空")
        if (clean.contains('\\')) throw IOException("目录名不能包含反斜杠")
        val dir = SmbFile(dirUrl(share, clean), cifsContext)
        if (!dir.exists()) dir.mkdirs()
        return clean
    }

    fun ensureDir(share: String, relativePath: String): SmbFile {
        val dir = SmbFile(dirUrl(share, relativePath), cifsContext)
        // 同一轮内已确认存在的目录不再重复探测（每个文件省一次往返）
        val key = dirKey(share, relativePath)
        if (!ensuredDirs.contains(key)) {
            if (!dir.exists()) dir.mkdirs()
            ensuredDirs.add(key)
        }
        return dir
    }

    /**
     * 上传单个文件。
     *
     * 路径 = 任务目标目录 + 按 [layout] 与拍摄时间算出的子目录；文件名保留手机上
     * 的原始名称，远端已有同名文件时按 [policy] 跳过 / 覆盖 / 重命名。
     *
     * 上传完成后把远端修改时间回写成源文件的修改时间——SMB 默认用"写入时刻"，
     * 不回写的话所有照片在 NAS 上都会显示成本次备份的时间，按时间排序就废了。
     */
    fun upload(
        file: SourceFile,
        share: String,
        remoteBase: String,
        layout: Layout,
        policy: ConflictPolicy,
        resolver: ContentResolver,
        /** 已写入远端的字节数，每 128 KB 回调一次。用于进度条与心跳日志。 */
        onBytes: ((Long) -> Unit)? = null,
        /**
         * 手动暂停检查点：每 128 KB 写入前调用一次，阻塞到用户继续（或抛出
         * [com.dsh.photobak.backup.PauseAbortedException] 中止）。抛出时清理本次临时文件，
         * 不会误删远端已有备份。
         */
        checkpoint: (() -> Unit)? = null,
        /** 卡死看门狗阈值：超过这么久没有字节推进就中止当前文件（0 或负数禁用）。 */
        stallMs: Long = StallGuard.DEFAULT_LIMIT_MS,
    ): UploadResult {
        checkpoint?.invoke()
        val relativeDir = RemotePath.join(remoteBase, RemotePath.subDir(layout, file.lastModified))
        // 一次列目录拿到目录存在性 + 同名文件 + 残留 .part 大小：
        // 之后每文件的同名策略判定与续传探测都在内存完成，不再逐文件发 stat。
        val snap = snapshot(share, relativeDir)
        val dir = if (snap != null) {
            SmbFile(dirUrl(share, relativeDir), cifsContext)
        } else {
            // 列不出目录（权限/协议异常）时退回逐文件探测，保证行为不降级
            ensureDir(share, relativeDir)
        }
        val originalName = file.remoteName()

        fun existsInDir(name: String): Boolean =
            if (snap != null) snap.containsKey(name.lowercase(Locale.US))
            else runCatching { SmbFile(dir, name).exists() }.getOrDefault(false)

        var reservedPrev: Long? = null
        val resolution = if (snap != null) {
            // 判定与「预占文件名」必须是原子的：并行上传的两个文件不能同时选中同一个 (1) 名字
            synchronized(reserveLock) {
                val res = ConflictDecision.resolve(originalName, policy, ::existsInDir)
                if (res is ConflictResolution.Use) {
                    // 预占：值为 -1（大小待上传完成后回填）；旧值用于失败回滚
                    reservedPrev = snap.put(res.name.lowercase(Locale.US), -1L)
                }
                res
            }
        } else {
            ConflictDecision.resolve(originalName, policy, ::existsInDir)
        }
        if (resolution is ConflictResolution.Skip) {
            return UploadResult(
                action = FileAction.SKIPPED,
                remotePath = RemotePath.join(relativeDir, originalName),
                message = "远端已有同名文件",
            )
        }

        val fileName = (resolution as ConflictResolution.Use).name
        // 注意：SmbFile(parent, name) 内部会调用 encodeRelativePath，
        // 这里必须传原始文件名，否则会双重编码。
        val target = SmbFile(dir, fileName)
        // 先写同目录隐藏临时文件，校验通过后再改名替换目标：
        // OVERWRITE / 重试失败时不会先截断旧文件或误删远端已有的完好备份。
        //
        // v1.7：临时文件按源文件稳定命名（`.photobak-<hash>.part`），重试/下一轮先看远端
        // 已有大小并追加续写，校验总字节后才原子改名；文件内容变了（大小/修改时间变）
        // token 随之变化，不会把旧内容续进新文件。
        val partName = UploadIntegrity.tempName(
            UploadIntegrity.fileToken(file.uri.toString(), file.size, file.lastModified)
        )
        val partKey = partName.lowercase(Locale.US)
        val temp = SmbFile(dir, partName)

        var resumeFrom = 0L
        if (file.size > 0L) {
            // 快照里有就没有再发 stat 的必要；快照里没有 .part 直接视为 0；
            // 只有「存在但大小未知（-1）」或没有快照时才回退到远端查询
            val knownPart = snap?.get(partKey)
            val partSize = when {
                snap != null && knownPart == null -> -1L
                snap != null && knownPart != null && knownPart >= 0L -> knownPart
                else -> runCatching { if (temp.exists()) temp.length() else -1L }.getOrDefault(-1L)
            }
            if (partSize in 1 until file.size) {
                resumeFrom = partSize
                LogBus.log("续传：${file.displayName} 从远端临时文件的 ${Formats.size(resumeFrom)} 处继续")
            } else if (partSize >= file.size) {
                // 残留的完整/超长 .part 无法确认内容是否一致，丢弃后从头传，避免续进坏数据
                runCatching { temp.delete() }
                snap?.remove(partKey)
            }
        }

        val rawInput = resolver.openInputStream(file.uri)
            ?: throw IOException("无法读取 ${file.displayName}")
        val digest = MessageDigest.getInstance("SHA-256")
        val input = DigestInputStream(rawInput, digest)

        var copied = resumeFrom
        var renamed = false
        // 卡死看门狗：socket 超时只覆盖"服务端不回包"，这里再兜一层"回包很慢/
        // 连接活着但字节不推进"，避免大文件无限挂住整轮备份。
        val stallGuard = if (stallMs > 0L) StallGuard(stallMs) else null
        try {
            input.use { source ->
                // 续传时先把本地文件前缀读掉（同时进入摘要），保证哈希覆盖整个文件
                var skipped = 0L
                val skipBuf = ByteArray(128 * 1024)
                while (skipped < resumeFrom) {
                    checkpoint?.invoke()
                    stallGuard?.progress()
                    val want = minOf(skipBuf.size.toLong(), resumeFrom - skipped).toInt()
                    val read = source.read(skipBuf, 0, want)
                    if (read < 0) throw IOException("本地文件在续传位置前提前结束：${file.displayName}")
                    skipped += read
                    onBytes?.invoke(skipped)
                }

                SmbFileOutputStream(temp, resumeFrom > 0L).use { sink ->
                    // 不用 copyTo：它吞掉全部中间过程，大文件上传期间界面与日志
                    // 只有"开始"没有下文，用户会以为卡死。自己循环才能报进度。
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        // 暂停在块边界生效：停在当前偏移，恢复后从下一块继续写，
                        // 不必丢弃已传的几十 MB；只有在块之间才会阻塞。
                        checkpoint?.invoke()
                        // 暂停等待不算传输停滞：每次通过检查点后重新计时
                        stallGuard?.progress()
                        val read = source.read(buffer)
                        if (read < 0) break
                        sink.write(buffer, 0, read)
                        copied += read
                        if (stallGuard != null) {
                            if (stallGuard.stalled()) {
                                throw IOException(
                                    "传输停滞：超过 ${stallGuard.limitSeconds()} 秒没有进展，已中止当前文件"
                                )
                            }
                            stallGuard.progress()
                        }
                        onBytes?.invoke(copied)
                    }
                    sink.flush()
                }
            }
            val sha256 = UploadIntegrity.hex(digest.digest())

            // 发送字节数先和本地核对（<0 的本地大小表示元数据缺失，跳过比对）；
            // 远端落盘大小留到改名后统一核对，少一次改名前的额外 stat。
            if (file.size > 0L && copied != file.size) {
                // .part 内容与本地对不上，留着只会让下次续进出错，先删掉
                runCatching { temp.delete() }
                snap?.remove(partKey)
                throw IOException(UploadIntegrity.problem(file.size, copied, file.size))
            }

            // SMB2 改名带 replace=true：一次性原子替换目标，旧文件在改名瞬间才被换掉
            temp.renameTo(target, true)
            renamed = true

            // 改名后再核对最终目标大小（服务端改名异常/截断时能发现）
            val finalSize = runCatching { target.length() }.getOrDefault(-1L)
            val afterMove = UploadIntegrity.problem(file.size, copied, finalSize)
            if (afterMove != null) throw IOException(afterMove)

            // 时间戳回写失败不影响文件本身，只影响列表排序，因此不让它中断上传
            if (file.lastModified > 0L) {
                runCatching { target.setLastModified(file.lastModified) }
                    .onFailure { LogBus.log("时间戳回写失败：${file.displayName} ${it.message}") }
            }

            // 目录快照同步：.part 消失、目标文件就位（后续文件判定同名时直接命中）
            snap?.let {
                it.remove(partKey)
                it[fileName.lowercase(Locale.US)] = file.size
            }

            return UploadResult(
                action = FileAction.UPLOADED,
                remotePath = RemotePath.join(relativeDir, fileName),
                sha256 = sha256,
                resumedFrom = resumeFrom,
            )
        } catch (t: Throwable) {
            // 回滚快照里预占的文件名，避免后续文件误以为这个名字已被占用
            snap?.let { s ->
                val key = fileName.lowercase(Locale.US)
                if (s[key] == -1L) {
                    val prev = reservedPrev
                    if (prev != null) s[key] = prev else s.remove(key)
                }
            }
            if (renamed) {
                // 已改名的目标若不是完整文件就不该留下
                runCatching { if (target.exists()) target.delete() }
                    .onFailure { LogBus.log("清理不完整目标失败：${file.displayName} ${it.message}") }
            }
            // 未改名的 `.part` 保留下来供下次断点续传（完整性不符时上面已删除）；
            // 长期残留由 cleanupStaleParts 清理。
            throw t
        }
    }

    private companion object {
        /** 各类 NAS 的系统目录：回收站、缩略图、快照。去重时一律跳过。 */
        val SKIP_DIRS = setOf(
            "\$recycle.bin", "system volume information", "lost+found",
            "@eadir", "#recycle", "#snapshot", ".snapshot", ".trash", ".trashes",
        )
    }
}
