package com.dsh.photobak.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 数据文件损坏（文件存在但无法解析）。
 *
 * 原文件保持不动，并在同目录保留一份 `.corrupt` 副本；调用方必须把它当作"读失败"
 * 提示用户，**禁止**按"空数据"继续覆盖写回——否则下一次保存会把整份配置/历史抹掉。
 */
class CorruptDataException(val file: File, cause: Throwable? = null) :
    IOException("数据文件损坏：${file.name}", cause)

/**
 * JSON 数据文件的原子读写。
 *
 * 写入：先写同目录 `.tmp` → `fd.sync()` → 原子 rename 覆盖目标。进程被杀/断电时目标
 * 要么是旧内容、要么是新内容，不会出现半截 JSON。失败抛 [IOException]，由调用方提示。
 *
 * 读取：文件不存在返回 null；解析失败时先把现场复制为 `<name>.corrupt`（只保留第一次
 * 的损坏内容），再抛 [CorruptDataException]。
 */
object AtomicFiles {

    const val CORRUPT_SUFFIX = ".corrupt"

    /** 覆盖旧版数据文件前保留的原样备份后缀（C3 覆盖安装可回退用）。 */
    const val BACKUP_SUFFIX = ".bak"

    fun writeText(file: File, text: String) {
        val dir = file.absoluteFile.parentFile
            ?: throw IOException("无法定位目录：${file.path}")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建目录：${dir.path}")
        val tmp = File(dir, "${file.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                // 落盘后再 rename，避免"rename 成功但内容还在页缓存"时断电丢文件
                out.fd.sync()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw IOException("写入失败：${file.name}", t)
        }
        try {
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: Exception) {
                // 个别文件系统不支持原子替换，退回普通替换（仍保证目标不出现半截内容）
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw IOException("写入失败：${file.name}", t)
        }
    }

    /**
     * 读取并解析 JSON。[parse] 抛出的任何异常都会被视为文件损坏。
     * 文件不存在返回 null；损坏时保留副本并抛 [CorruptDataException]。
     */
    fun <T> readJson(file: File, parse: (String) -> T): T? {
        if (!file.exists()) return null
        return try {
            parse(file.readText())
        } catch (t: Throwable) {
            preserveCorrupt(file)
            throw CorruptDataException(file, t)
        }
    }

    /** 保留损坏现场，供事后恢复；已有副本时不覆盖最早的那份。 */
    fun preserveCorrupt(file: File) {
        runCatching {
            val backup = File(file.parentFile, file.name + CORRUPT_SUFFIX)
            if (!backup.exists()) file.copyTo(backup)
        }
    }

    /**
     * 覆盖 v1.7.1 旧数据文件前留一份原样字节备份 `<name>.bak`（C3：覆盖安装后可回退）。
     *
     * - 只保留最早的一份：`.bak` 已存在时直接返回，不覆盖；
     * - 字节级复制（不经过 parse/encode，保证「原样」），走 `.tmp` + fsync + rename 防半截备份；
     * - 备份失败（磁盘满/无权限）返回 null 且不抛错：调用方照常写盘——v2 写出的文件
     *   v1.7.1 仍可读，备份只是回退保险，不能阻断正常保存。
     */
    fun preserveBackup(file: File): File? {
        if (!file.exists()) return null
        val backup = File(file.parentFile, file.name + BACKUP_SUFFIX)
        if (backup.exists()) return backup
        val tmp = File(file.parentFile, backup.name + ".tmp")
        try {
            file.inputStream().use { input ->
                FileOutputStream(tmp).use { out ->
                    input.copyTo(out)
                    out.fd.sync()
                }
            }
            try {
                Files.move(tmp.toPath(), backup.toPath())
            } catch (e: Exception) {
                Files.move(tmp.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return backup
        } catch (t: Throwable) {
            tmp.delete()
            return null
        }
    }
}
