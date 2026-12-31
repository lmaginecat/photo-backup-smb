package com.dsh.photobak.domain.path

import com.dsh.photobak.domain.model.Layout
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * 远端路径与文件名的纯计算规则。
 *
 * 刻意不依赖 Android 类型，这样目标目录怎么算、重名怎么加后缀这类
 * 容易出错的逻辑可以直接用 JVM 单测覆盖（见 `app/src/test`）。
 */
object RemotePath {

    /** SMB / Windows 两侧都不接受的字符，另有结尾的点和空格。 */
    private val ILLEGAL = Regex("[\\\\/:*?\"<>|\\r\\n\\u0000-\\u001F]")

    /** 单段文件名的安全上限，给重命名后缀留出余量。 */
    private const val MAX_NAME_LENGTH = 180

    /**
     * 按 [layout] 与拍摄时间算出子目录（相对任务目标目录）。
     *
     * 用文件自身的修改时间而不是当前时间：补传两年前的照片时，
     * 它应该落在两年前的目录里，而不是今天。
     */
    fun subDir(layout: Layout, lastModified: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        if (layout == Layout.FLAT) return ""
        val millis = if (lastModified > 0L) lastModified else System.currentTimeMillis()
        val date = Instant.ofEpochMilli(millis).atZone(zone)
        return when (layout) {
            Layout.FLAT -> ""
            Layout.YEAR -> String.format(Locale.US, "%04d", date.year)
            Layout.YEAR_MONTH -> String.format(Locale.US, "%04d/%02d", date.year, date.monthValue)
            Layout.YEAR_MONTH_DAY -> String.format(
                Locale.US, "%04d/%02d/%02d", date.year, date.monthValue, date.dayOfMonth
            )
        }
    }

    /**
     * 一个源文件按默认规则会落到远端的路径（相对共享根）：目标目录 + 保存结构 + 原始文件名。
     *
     * 与上传路径的前半段规则一致；不含同名 RENAME 产生的 ` (n)` 后缀。
     * 去重台账用它判断"这个源文件的目标落点是不是已经被去重删过"。
     */
    fun destination(
        remoteDir: String,
        layout: Layout,
        lastModified: Long,
        remoteName: String,
    ): String = join(remoteDir, subDir(layout, lastModified), sanitize(remoteName))

    /** 拼接相对路径，自动去掉各段首尾多余斜杠与空段。 */
    fun join(vararg parts: String): String =
        parts.map { it.trim().trim('/') }
            .filter { it.isNotBlank() }
            .joinToString("/")

    /** 去掉非法字符，保留原始文件名（含扩展名），过长时在扩展名前截断。 */
    fun sanitize(name: String): String {
        val cleaned = name.replace(ILLEGAL, "_").trim().trimEnd('.', ' ')
        val safe = cleaned.ifBlank { "unnamed" }
        if (safe.length <= MAX_NAME_LENGTH) return safe

        val dot = safe.lastIndexOf('.')
        return if (dot > 0 && safe.length - dot <= 12) {
            safe.substring(0, MAX_NAME_LENGTH - (safe.length - dot)) + safe.substring(dot)
        } else {
            safe.substring(0, MAX_NAME_LENGTH)
        }
    }

    /** `IMG_0001.jpg` + 2 → `IMG_0001 (2).jpg`；无扩展名时后缀直接追加。 */
    fun withSuffix(name: String, index: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) {
            "${name.substring(0, dot)} ($index)${name.substring(dot)}"
        } else {
            "$name ($index)"
        }
    }
}
