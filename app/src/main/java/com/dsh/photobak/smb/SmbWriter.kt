package com.dsh.photobak.smb

import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.Layout
import com.dsh.photobak.domain.path.RemotePath
import com.dsh.photobak.domain.plan.ConflictDecision
import com.dsh.photobak.domain.plan.ConflictResolution
import com.dsh.photobak.domain.plan.StallGuard
import com.dsh.photobak.domain.plan.UploadIntegrity
import com.dsh.photobak.util.Formats
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * SMB 写路径：上传（含断点续传/同名策略/校验改名/时间戳回写）、删除、移动与目录维护。
 * 连接、URL 与目录快照由 [SmbGateway] 提供；只读探测复用 [SmbReader]。
 */
class SmbWriter(
    private val gateway: SmbGateway,
    private val reader: SmbReader,
) {

    private val fs get() = gateway.fs
    private val log get() = gateway.log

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
        source: SmbUploadSource,
        share: String,
        remoteBase: String,
        layout: Layout,
        policy: ConflictPolicy,
        /** 打开源文件的输入流；返回 null 视为无法读取。 */
        openInput: (SmbUploadSource) -> java.io.InputStream?,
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
        val relativeDir = RemotePath.join(remoteBase, RemotePath.subDir(layout, source.lastModified))
        // 一次列目录拿到目录存在性 + 同名文件 + 残留 .part 大小：
        // 之后每文件的同名策略判定与续传探测都在内存完成，不再逐文件发 stat。
        val snap = gateway.snapshot(share, relativeDir)
        if (snap == null) {
            // 列不出目录（权限/协议异常）时退回逐文件探测，保证行为不降级
            gateway.ensureDir(share, relativeDir)
        }
        val originalName = RemotePath.sanitize(source.displayName)

        fun existsInDir(name: String): Boolean =
            if (snap != null) snap.containsKey(name.lowercase(Locale.US))
            else runCatching { fs.exists(gateway.childUrl(share, relativeDir, name)) }.getOrDefault(false)

        var reservedPrev: Long? = null
        val resolution = if (snap != null) {
            // 判定与「预占文件名」必须是原子的：并行上传的两个文件不能同时选中同一个 (1) 名字
            gateway.withReserveLock {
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
        // 先写同目录隐藏临时文件，校验通过后再改名替换目标：
        // OVERWRITE / 重试失败时不会先截断旧文件或误删远端已有的完好备份。
        //
        // 临时文件按源文件稳定命名（`.photobak-<hash>.part`），重试/下一轮先看远端
        // 已有大小并追加续写，校验总字节后才原子改名；文件内容变了（大小/修改时间变）
        // token 随之变化，不会把旧内容续进新文件。
        val partName = UploadIntegrity.tempName(
            UploadIntegrity.fileToken(source.token, source.size, source.lastModified)
        )
        val partKey = partName.lowercase(Locale.US)
        val targetUrl = gateway.childUrl(share, relativeDir, fileName)
        val tempUrl = gateway.childUrl(share, relativeDir, partName)

        var resumeFrom = 0L
        if (source.size > 0L) {
            // 快照里有就没有再发 stat 的必要；快照里没有 .part 直接视为 0；
            // 只有「存在但大小未知（-1）」或没有快照时才回退到远端查询
            val knownPart = snap?.get(partKey)
            val partSize = when {
                snap != null && knownPart == null -> -1L
                snap != null && knownPart != null && knownPart >= 0L -> knownPart
                else -> runCatching { if (fs.exists(tempUrl)) fs.length(tempUrl) else -1L }.getOrDefault(-1L)
            }
            if (partSize in 1 until source.size) {
                resumeFrom = partSize
                log("续传：${source.displayName} 从远端临时文件的 ${Formats.size(resumeFrom)} 处继续")
            } else if (partSize >= source.size) {
                // 残留的完整/超长 .part 无法确认内容是否一致，丢弃后从头传，避免续进坏数据
                runCatching { fs.delete(tempUrl) }
                snap?.remove(partKey)
            }
        }

        val rawInput = openInput(source)
            ?: throw IOException("无法读取 ${source.displayName}")
        val digest = MessageDigest.getInstance("SHA-256")
        val input = DigestInputStream(rawInput, digest)

        var copied = resumeFrom
        var renamed = false
        // 卡死看门狗：socket 超时只覆盖"服务端不回包"，这里再兜一层"回包很慢/
        // 连接活着但字节不推进"，避免大文件无限挂住整轮备份。
        val stallGuard = if (stallMs > 0L) StallGuard(stallMs) else null
        try {
            input.use { sourceStream ->
                // 续传时先把本地文件前缀读掉（同时进入摘要），保证哈希覆盖整个文件
                var skipped = 0L
                val skipBuf = ByteArray(128 * 1024)
                while (skipped < resumeFrom) {
                    checkpoint?.invoke()
                    stallGuard?.progress()
                    val want = minOf(skipBuf.size.toLong(), resumeFrom - skipped).toInt()
                    val read = sourceStream.read(skipBuf, 0, want)
                    if (read < 0) throw IOException("本地文件在续传位置前提前结束：${source.displayName}")
                    skipped += read
                    onBytes?.invoke(skipped)
                }

                fs.openOutput(tempUrl, resumeFrom > 0L).use { sink ->
                    // 不用 copyTo：它吞掉全部中间过程，大文件上传期间界面与日志
                    // 只有"开始"没有下文，用户会以为卡死。自己循环才能报进度。
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        // 暂停在块边界生效：停在当前偏移，恢复后从下一块继续写，
                        // 不必丢弃已传的几十 MB；只有在块之间才会阻塞。
                        checkpoint?.invoke()
                        // 暂停等待不算传输停滞：每次通过检查点后重新计时
                        stallGuard?.progress()
                        val read = sourceStream.read(buffer)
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
            if (source.size > 0L && copied != source.size) {
                // .part 内容与本地对不上，留着只会让下次续进出错，先删掉
                runCatching { fs.delete(tempUrl) }
                snap?.remove(partKey)
                throw IOException(UploadIntegrity.problem(source.size, copied, source.size))
            }

            // SMB2 改名带 replace=true：一次性原子替换目标，旧文件在改名瞬间才被换掉
            fs.rename(tempUrl, targetUrl, true)
            renamed = true

            // 改名后再核对最终目标大小（服务端改名异常/截断时能发现）
            val finalSize = runCatching { fs.length(targetUrl) }.getOrDefault(-1L)
            val afterMove = UploadIntegrity.problem(source.size, copied, finalSize)
            if (afterMove != null) throw IOException(afterMove)

            // 时间戳回写失败不影响文件本身，只影响列表排序，因此不让它中断上传
            if (source.lastModified > 0L) {
                runCatching { fs.setLastModified(targetUrl, source.lastModified) }
                    .onFailure { log("时间戳回写失败：${source.displayName} ${it.message}") }
            }

            // 目录快照同步：.part 消失、目标文件就位（后续文件判定同名时直接命中）
            snap?.let {
                it.remove(partKey)
                it[fileName.lowercase(Locale.US)] = source.size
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
                runCatching { if (fs.exists(targetUrl)) fs.delete(targetUrl) }
                    .onFailure { log("清理不完整目标失败：${source.displayName} ${it.message}") }
            }
            // 未改名的 `.part` 保留下来供下次断点续传（完整性不符时上面已删除）；
            // 长期残留由 cleanupStaleParts 清理。
            throw t
        }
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
        val targetUrl = gateway.childUrl(share, parentPath, name)
        if (!fs.exists(targetUrl)) return
        fs.delete(targetUrl)
        if (runCatching { fs.exists(targetUrl) }.getOrDefault(false)) {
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

        val fromParent = from.substringBeforeLast('/', "")
        val fromName = from.substringAfterLast('/')
        val sourceUrl = gateway.childUrl(share, fromParent, fromName)
        if (!fs.exists(sourceUrl)) throw IOException("源文件不存在：$from")

        val toParent = to.substringBeforeLast('/', "")
        val toName = to.substringAfterLast('/')
        val destDirUrl = gateway.dirUrl(share, toParent)
        if (!fs.exists(destDirUrl)) fs.mkdirs(destDirUrl)
        val destUrl = gateway.childUrl(share, toParent, toName)

        fs.rename(sourceUrl, destUrl, false)
        // 用新 URL 复核，避免旧对象属性缓存给出改名前的 exists 结果
        val sourceCheck = gateway.dirUrl(share, from)
        val destCheck = gateway.dirUrl(share, to)
        val sourceGone = !runCatching { fs.exists(sourceCheck) }.getOrDefault(true)
        val destThere = runCatching { fs.exists(destCheck) }.getOrDefault(false)
        if (!sourceGone || !destThere) throw IOException("移动失败，可能没有权限：$from")
    }

    /**
     * 递归删除目录及其全部内容。仅用于回收站过期清理，调用方必须先用
     * [com.dsh.photobak.util.RecycleBin.isOwnedPath] 限定范围。
     */
    fun deleteTree(share: String, path: String) {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) throw IOException("不能删除共享根目录")
        val dirUrl = gateway.dirUrl(share, clean)
        if (!fs.exists(dirUrl)) return
        val children = fs.listFiles(dirUrl) ?: emptyList()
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
        fs.delete(dirUrl)
        if (runCatching { fs.exists(dirUrl) }.getOrDefault(false)) {
            throw IOException("目录删除失败：$clean")
        }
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
        val dirUrl = gateway.dirUrl(share, clean)
        if (!runCatching { fs.exists(dirUrl) }.getOrDefault(false)) return 0
        val children = runCatching { fs.listFiles(dirUrl) }.getOrNull() ?: return 0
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

    /** 只允许删除空目录，避免误删已有备份。 */
    fun deleteEmptyDir(share: String, path: String) {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) throw IOException("不能删除共享根目录")
        if (!reader.dirExists(share, clean)) throw IOException("目录不存在")
        if (!reader.isDirEmpty(share, clean)) throw IOException("目录非空，请先清理内容")
        val dirUrl = gateway.dirUrl(share, clean)
        // jcifs-ng 的 delete() 返回 void，删除后自行复查
        fs.delete(dirUrl)
        if (runCatching { fs.exists(dirUrl) }.getOrDefault(false)) {
            throw IOException("删除失败，可能没有权限")
        }
    }

    /** 创建目录（支持多级），返回规范化后的相对路径。 */
    fun createDir(share: String, path: String): String {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) throw IOException("目录名不能为空")
        if (clean.contains('\\')) throw IOException("目录名不能包含反斜杠")
        val dirUrl = gateway.dirUrl(share, clean)
        if (!fs.exists(dirUrl)) fs.mkdirs(dirUrl)
        return clean
    }
}
