package com.dsh.photobak.util

import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 去重回收站的路径与过期规则（纯计算，不碰 SMB）。
 *
 * 布局：`<共享根>/.photobak-recycle/<yyyyMMdd>/<原相对路径>`。
 * - 放在共享根下、以点开头的隐藏目录：不占上传带宽，且 [SmbClient.scanFiles] 的
 *   skipDir 会跳过点目录，回收站里的旧副本不会再次参与去重；
 * - 按日期分目录，[isExpired] 到期后整目录删除（超 30 天）；
 * - 目标重名时在文件名后加 `-1`、`-2`… 保证同一天多次清理同一路径不会互相覆盖。
 */
object RecycleBin {

    const val ROOT = ".photobak-recycle"
    const val KEEP_DAYS = 30

    /** 当天日期戳（yyyyMMdd）。按本地时区，和用户感知的"保留 30 天"一致。 */
    fun dayStamp(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = zone }.format(Date(nowMs))

    /**
     * 计算回收站目标路径。
     *
     * @param exists 目标是否已存在（由 SMB 查询提供）；重名时自动追加序号。
     */
    fun targetPath(
        originalPath: String,
        day: String,
        exists: (String) -> Boolean = { false },
    ): String {
        val clean = originalPath.trim().replace('\\', '/').trim('/')
        require(clean.isNotEmpty()) { "路径为空" }
        val base = "$ROOT/$day/$clean"
        if (!exists(base)) return base

        val slash = clean.lastIndexOf('/')
        val dir = if (slash >= 0) clean.substring(0, slash + 1) else ""
        val name = clean.substring(slash + 1)
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (index in 1..MAX_COLLISION) {
            val candidate = "$ROOT/$day/$dir$stem-$index$ext"
            if (!exists(candidate)) return candidate
        }
        throw IllegalStateException("回收站目标重名过多：$clean")
    }

    /**
     * [day] 是否已超过保留期。日期格式不合法时返回 false（宁可留着，不误删）。
     * 归档当天算第 1 天，满 [keepDays] 天后（即第 keepDays+1 天）才算过期：
     * 11-27 归档的副本保留到 12-27 结束，12-28 清理。
     */
    fun isExpired(day: String, today: String, keepDays: Int = KEEP_DAYS): Boolean {
        val from = parseDay(day) ?: return false
        val to = parseDay(today) ?: return false
        return ChronoUnit.DAYS.between(from, to) > keepDays.coerceAtLeast(1)
    }

    /** 路径是否位于回收站内（防误删检查）。 */
    fun isOwnedPath(path: String): Boolean {
        val clean = path.trim().replace('\\', '/').trim('/')
        return clean == ROOT || clean.startsWith("$ROOT/")
    }

    private fun parseDay(day: String): LocalDate? {
        if (!Regex("\\d{8}").matches(day)) return null
        return runCatching { LocalDate.parse(day, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull()
    }

    private const val MAX_COLLISION = 1_000
}
