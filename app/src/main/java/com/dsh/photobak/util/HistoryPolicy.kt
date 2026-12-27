package com.dsh.photobak.util

/**
 * 备份记录写入策略（纯 JVM）。
 *
 * 自动检查（定时 / 网络 / 相册事件）如果既没有上传也没有清理重复副本，
 * 这一轮的结果就是「无新文件，已是最新状态」。这类空轮次不写备份记录：
 * 否则每个任务每轮多一条，历史不设条数上限（只按 120 天保留），
 * 会把 history.json 越写越大（真机曾出现 9948 条 / 4.7MB，其中绝大多数是空轮次），
 * 还会连累首页/记录页的读取与写盘耗时。
 *
 * 手动执行始终记录——用户点了要有结果可看；自动轮次只有真的做了事（去重清理）才记。
 */
object HistoryPolicy {

    /**
     * @param automatic 本次是否为自动触发（即需要检查 Wi-Fi / 充电等触发条件；手动执行为 false）
     * @param deduped 本轮去重删除的重复副本数量
     * @return true 表示「无新文件」这一轮仍要写入备份记录
     */
    fun recordNoNewFiles(automatic: Boolean, deduped: Int): Boolean = !automatic || deduped > 0
}
