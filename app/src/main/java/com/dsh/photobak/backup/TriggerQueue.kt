package com.dsh.photobak.backup

/**
 * 备份请求队列：服务正在跑时，新的**显式**请求不丢弃，而是合并到下一批。
 *
 * 为什么需要它：早期 `maybeRun` 在 `running` 时直接 `return`，于是
 * - 打开 App 时先发出的「自动执行」请求会被随后注册网络回调触发的整轮备份吃掉；
 * - 连点两个任务的「立即执行」，第二个静默消失。
 * 用户看到的就是"点了/开了但没反应"，而日志里一条错误都没有。
 *
 * 自动事件（网络变化、相册新增）仍由调用方自行节流，不进这个队列。
 */
class TriggerQueue {

    data class Batch(
        val trigger: String,
        val profileIds: List<String>,
        /** 批内只要有一次全量请求，就按全量执行（全量包含增量）。 */
        val forceAll: Boolean,
        /** 批内只要有一次手动请求，就按手动执行（忽略任务的 Wi-Fi / 充电条件）。 */
        val manual: Boolean,
    )

    private val ids = LinkedHashSet<String>()
    private var trigger = ""
    private var forceAll = false
    private var manual = false

    val isEmpty: Boolean
        get() = ids.isEmpty()

    val size: Int
        get() = ids.size

    /** 队列里的任务 id（供界面显示"排队中"）。 */
    val pendingIds: List<String>
        get() = ids.toList()

    /**
     * 入队。
     *
     * @return true 表示确实新增了内容；false 表示这个任务已在队列里且没有新增全量标记。
     */
    fun offer(
        trigger: String,
        profileIds: List<String>,
        forceAll: Boolean,
        manual: Boolean = false,
    ): Boolean {
        val added = profileIds.count { ids.add(it) }
        if (this.trigger.isBlank() && added > 0) this.trigger = trigger

        val fullFlagChanged = forceAll && !this.forceAll
        val manualFlagChanged = manual && !this.manual
        if (forceAll) this.forceAll = true
        // 同一任务若先由自动事件入队、又被用户手动点名，必须升级为手动，
        // 否则用户显式执行的请求会被 Wi-Fi / 充电条件拦下。
        if (manual) this.manual = true
        return added > 0 || fullFlagChanged || manualFlagChanged
    }

    /** 清空队列（用户主动「停止」时丢弃尚未开始的排队任务）。 */
    fun clear() {
        ids.clear()
        trigger = ""
        forceAll = false
        manual = false
    }

    /** 取出并清空。空队列返回 null。 */
    fun drain(): Batch? {
        if (ids.isEmpty()) return null
        val batch = Batch(trigger.ifBlank { DEFAULT_TRIGGER }, ids.toList(), forceAll, manual)
        ids.clear()
        trigger = ""
        forceAll = false
        manual = false
        return batch
    }

    private companion object {
        const val DEFAULT_TRIGGER = "排队执行"
    }
}
