package com.dsh.photobak.util

import jcifs.smb.NtStatus
import jcifs.smb.SmbException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 把 SMB / 网络异常翻译成「固定错误码 + 一句人话 + 建议动作」。
 *
 * 背景：jcifs-ng 抛出的异常常常是 `SmbException: 0xC000006D` 或一串英文堆栈，
 * 直接打到界面/明细里普通用户看不懂，也不知道下一步该点哪里。这里统一映射：
 * - 已知 NT_STATUS 走固定错误码（Err-01 ~ Err-09）；
 * - 超时/连不上/主机不可达归到网络类；
 * - 无法识别的异常也给出 Err-99，并保留短原因便于排障。
 *
 * 纯 JVM，可直接单测（jcifs-ng 是普通 Java 库）。
 */
object SmbErrors {

    data class Friendly(
        val code: String,
        val title: String,
        val suggestion: String = "",
        /** 原始异常摘要，仅用于日志/详情，不直接给普通用户看。 */
        val detail: String = "",
    ) {
        val text: String
            get() = buildString {
                append('[').append(code).append("] ").append(title)
                if (suggestion.isNotBlank()) append("：").append(suggestion)
            }

        val withDetail: String
            get() = if (detail.isBlank()) text else "$text（$detail）"
    }

    fun describe(t: Throwable): Friendly {
        val detail = buildDetail(t)
        val status = findStatus(t)
        if (status != null) {
            friendlyForStatus(status, detail)?.let { return it }
        }

        val message = generateSequence(t) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" | ")
        val lower = message.lowercase()

        when {
            message.contains("传输停滞") -> return Friendly(
                "Err-08", "传输停滞，已中止该文件", "检查网络/Wi-Fi 信号后会自动重试，无需手动处理", detail
            )
            lower.contains("timed out") || lower.contains("timeout") || lower.contains("超时") ||
                t is SocketTimeoutException || t is InterruptedIOException -> return Friendly(
                "Err-06", "服务器响应超时", "确认手机与服务器在同一 Wi-Fi、服务器未休眠后重试", detail
            )
            lower.contains("failed to connect") || lower.contains("connection refused") ||
                lower.contains("no route to host") || lower.contains("network is unreachable") ||
                lower.contains("connection reset") || lower.contains("broken pipe") ||
                t is ConnectException || t is NoRouteToHostException ||
                t is PortUnreachableException || t is UnknownHostException || t is SocketException -> return Friendly(
                "Err-01", "无法连接服务器", "检查服务器地址、电源与 Wi-Fi；地址变了可用「扫描局域网」重选", detail
            )
            message.contains("共享") && message.contains("不存在") -> return Friendly(
                "Err-03", "共享名不存在或已变化", "点「检测共享名」重选当前共享", detail
            )
            message.contains("无法连接") -> return Friendly(
                "Err-01", "无法连接服务器", "检查服务器地址、电源与 Wi-Fi", detail
            )
            t is IOException && message.isNotBlank() && message.any { it.code in 0x4E00..0x9FFF } ->
                // 业务层自己抛出的中文 IOException，本身已经是可操作提示，保留原文
                return Friendly("Err-99", message, "", detail)
        }
        return Friendly(
            "Err-99",
            "传输失败",
            "请稍后重试；若持续失败可查看运行日志或更换目标目录",
            detail,
        )
    }

    /** 异常链里第一个非 0 的 NT_STATUS；找不到再从消息里的 0xC000xxxx 兜底解析。 */
    private fun findStatus(t: Throwable): Int? {
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < 8) {
            val error = current
            if (error is SmbException) {
                val status = runCatching { error.getNtStatus() }.getOrDefault(0)
                if (status != 0) return status
            }
            current = error.cause
            depth++
        }
        val message = runCatching { t.message }.getOrNull().orEmpty()
        val match = Regex("0x([0-9a-fA-F]{8})").find(message) ?: return null
        return match.groupValues[1].toLong(16).toInt()
    }

    private fun friendlyForStatus(status: Int, detail: String): Friendly? = when (status) {
        NtStatus.NT_STATUS_LOGON_FAILURE,
        NtStatus.NT_STATUS_PASSWORD_EXPIRED,
        NtStatus.NT_STATUS_ACCOUNT_DISABLED,
        NtStatus.NT_STATUS_ACCOUNT_LOCKED_OUT -> Friendly(
            "Err-02", "用户名或密码错误", "请检查用户名、密码（含域）后重新保存连接", detail
        )
        NtStatus.NT_STATUS_ACCESS_DENIED,
        NtStatus.NT_STATUS_NETWORK_ACCESS_DENIED -> Friendly(
            "Err-04", "账号没有访问权限", "请确认该账号对共享与目标目录有读写权限", detail
        )
        NtStatus.NT_STATUS_BAD_NETWORK_NAME,
        NtStatus.NT_STATUS_NETWORK_NAME_DELETED -> Friendly(
            "Err-03", "共享名不存在或已变化", "点「检测共享名」重选当前共享", detail
        )
        NtStatus.NT_STATUS_DISK_FULL -> Friendly(
            "Err-05", "远端存储空间不足", "清理服务器磁盘或调整单次上传数量后再试", detail
        )
        NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND -> Friendly(
            "Err-07", "远端文件或目录不存在", "可能已被移动或删除，下次执行会重新扫描", detail
        )
        NtStatus.NT_STATUS_SHARING_VIOLATION -> Friendly(
            "Err-09", "文件正被其他程序占用", "关闭服务器上占用该文件的程序后重试", detail
        )
        else -> null
    }

    private fun buildDetail(t: Throwable): String {
        val raw = generateSequence(t) { it.cause }
            .take(3)
            .joinToString(" <- ") { error ->
                val message = error.message?.trim().orEmpty()
                if (message.isBlank()) error.javaClass.simpleName else "${error.javaClass.simpleName}: $message"
            }
        return raw.take(160)
    }
}
