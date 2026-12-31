package com.dsh.photobak.domain.run

/**
 * 恢复/保活任务（RestoreWorker）的动作决策，纯 JVM 便于单测。
 *
 * 背景：周期任务每 15 分钟跑一次，过去只要服务器可达就调用 `startForNetwork`，
 * 导致「服务明明活着、也没有新文件」也会每 15 分钟触发一整轮自动备份并逐任务写历史
 * （真机曾累计 9948 条 / 4.7MB 历史，其中 7202 条是定时检查空轮次）。
 *
 * 现在把职责拆开：
 * - 周期检查只做**保活**：服务活着就什么都不做，服务不在才拉起（不触发备份）；
 * - 只有真正的「网络断开后重连」一次性任务（[triggerBackup] = true）才拉起并跑一轮。
 */
object RestorePolicy {

    enum class Action {
        /** 不需要动作（开关已关，或服务已活着且无需触发备份）。 */
        NONE,
        /** 服务器可达但服务不在：只拉起保活，不触发备份。 */
        START_KEEPALIVE,
        /** 真实的网络恢复边沿：拉起服务并立刻跑一轮自动备份。 */
        START_AND_RUN,
        /** 开关开着但服务器不可达：确保服务不留在后台。 */
        STOP,
    }

    fun action(
        serviceEnabled: Boolean,
        reachable: Boolean,
        serviceAlive: Boolean,
        triggerBackup: Boolean,
    ): Action = when {
        !serviceEnabled -> Action.NONE
        !reachable -> Action.STOP
        triggerBackup -> Action.START_AND_RUN
        serviceAlive -> Action.NONE
        else -> Action.START_KEEPALIVE
    }
}
