package com.dsh.photobak.domain.run

/**
 * 执行前的服务器可达性门禁决策（纯 JVM，便于单测）。
 *
 * 用户口径：没连到备份服务器时，"进入 App 自动执行 / 立即执行 / 一键执行"
 * 一律不执行——不写历史、不启动服务，但要给出明确提示，不能静默无反应。
 *
 * 这里只做决策与文案生成；真正探测（SMB 445，带 TTL 缓存）由调用方完成。
 */
object RunGateDecision {

    enum class Entry(val label: String) {
        APP_OPEN("打开 App 自动执行"),
        SINGLE("立即执行"),
        BATCH("一键执行"),
        ON_ENABLE("开启自动执行"),
    }

    data class Decision(val allowed: Boolean, val message: String)

    /**
     * [reachable] 为服务器 445 端口是否可达。不可达时给出可操作的提示文案。
     */
    fun decide(reachable: Boolean, entry: Entry): Decision = if (reachable) {
        Decision(true, "")
    } else {
        Decision(false, "连不到备份服务器，${entry.label}未执行（请确认已连到服务器所在网络）")
    }
}
