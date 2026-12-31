package com.dsh.photobak.ui

import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.util.Formats

/**
 * 顶部状态卡在「没有任何备份记录」时的文案。
 *
 * 抽成纯函数是因为这里有个容易写错的点：「没有记录」≠「没有任务」。
 * 典型场景是设备一直连不到备份服务器——v1.5.2 起离线时三个执行入口都会被门禁
 * 拦截，任务有配置但从不执行，自然也不会写历史。此时若提示「先添加一个备份任务」
 * 就是错的：任务明明就在，用户会更困惑。
 *
 * 因此按任务数区分：
 * - 有任务、无记录：说明任务已配置、只是还没备份过，并提示连接服务器；
 * - 无任务、无记录：才提示先添加任务。
 *
 * @param profileCount 当前配置的任务数（含无效任务也无妨，至少说明用户建过东西）
 */
object StatusCardText {
    fun noHistory(profileCount: Int): Pair<String, String> = if (profileCount > 0) {
        "尚未备份" to "已配置 $profileCount 个任务，连上备份服务器后会自动执行"
    } else {
        "尚未备份" to "先添加一个备份任务"
    }

    /** 有历史记录时的标题：「上次备份 xx 分钟前」。 */
    fun lastRunTitle(startedAt: Long, now: Long = System.currentTimeMillis()): String =
        "上次备份 " + Formats.relative(startedAt, now)

    /** 有历史记录时的详情：任务名 · 结果 · 补充消息。 */
    fun lastRunDetail(record: BackupRecord): String = buildString {
        append(record.profileName)
        append(" · ")
        append(record.status.label)
        if (record.message.isNotBlank()) {
            append(" · ")
            append(record.message)
        }
    }
}
