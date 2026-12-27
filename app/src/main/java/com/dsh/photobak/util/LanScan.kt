package com.dsh.photobak.util

/**
 * 局域网扫描的纯计算部分：由本机 IPv4 推出同网段 /24 的候选地址。
 * 实际端口探测与 mDNS 在 [com.dsh.photobak.LanScanner] 里完成。
 */
object LanScan {

    /**
     * 生成同网段候选主机（1..254，排除本机地址）。
     * 输入不合法（不是 IPv4、含端口、空）时返回空列表，由调用方提示用户。
     */
    fun candidateHosts(localIp: String): List<String> {
        val parts = localIp.trim().split('.')
        if (parts.size != 4) return emptyList()
        val octets = parts.map { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return emptyList()
            part.toIntOrNull()?.takeIf { it in 0..255 } ?: return emptyList()
        }
        val prefix = "${octets[0]}.${octets[1]}.${octets[2]}"
        val self = octets[3]
        return (1..254).filter { it != self }.map { "$prefix.$it" }
    }

    /** 把 mDNS 发现的主机与端口扫描结果合并去重：mDNS 结果排前，端口扫描按末段数字排序。 */
    fun mergeHosts(mdns: List<String>, scanned: List<String>): List<String> {
        val merged = LinkedHashSet<String>()
        mdns.map { it.trim().trim('[', ']') }.filter { it.isNotBlank() }.forEach { merged += it }
        scanned.map { it.trim() }.filter { it.isNotBlank() }
            .sortedBy { it.substringAfterLast('.').toIntOrNull() ?: Int.MAX_VALUE }
            .forEach { merged += it }
        return merged.toList()
    }
}
