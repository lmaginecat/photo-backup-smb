package com.dsh.photobak.domain.run

/**
 * 任务触发条件（仅 Wi-Fi / 仅充电）的生效范围决策，纯 JVM 便于单测。
 *
 * 用户口径：每个任务里配置的触发条件只在**自动触发**时生效；
 * 手动「立即执行」「上传全部文件」「一键执行」一律不看条件，直接执行。
 *
 * 判定以本次请求的 `manual` 标记为准（由 Service 层按入口显式传入），
 * [isManual] 用于按触发来源识别一次性请求，例如「打开 App 自动执行」、
 * 「开启自动执行」虽然走 [com.dsh.photobak.backup.BackupService.startBatch]，
 * 但都属于自动触发，仍要检查任务条件。
 */
object TriggerPolicy {

    const val TRIGGER_MANUAL = "手动"
    const val TRIGGER_MANUAL_FULL = "手动-全量"
    const val TRIGGER_RUN_ALL = "一键执行"

    /** 内部续传与排队默认来源，都不是用户显式手动触发。 */
    const val TRIGGER_CONTINUE = "继续上传"
    const val TRIGGER_QUEUED = "排队执行"

    private val MANUAL_TRIGGERS = setOf(
        TRIGGER_MANUAL,
        TRIGGER_MANUAL_FULL,
        TRIGGER_RUN_ALL,
    )

    fun isManual(trigger: String): Boolean = trigger in MANUAL_TRIGGERS

    /** 返回 true 表示本次执行需要检查任务的 Wi-Fi / 充电条件。 */
    fun shouldCheckConditions(manual: Boolean): Boolean = !manual
}
