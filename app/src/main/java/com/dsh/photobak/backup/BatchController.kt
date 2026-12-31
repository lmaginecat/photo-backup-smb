package com.dsh.photobak.backup

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.dsh.photobak.appContainer
import com.dsh.photobak.backupEngine
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.domain.run.TriggerPolicy
import com.dsh.photobak.scheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 批次执行控制：节流/防抖、排队、逐任务执行、连续续传与整轮汇总。
 *
 * 自 v1 `BackupService` 拆出（行为与文案逐条不变）：Service 只保留生命周期与
 * 触发监听，批次逻辑全部在这里；[running] 表示当前是否有一批任务在执行。
 */
internal class BatchController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val notifier: BackupNotifier,
) {
    private val runCtl get() = context.appContainer.run
    private val logs get() = context.appContainer.logs
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 是否有一批任务正在执行（含排队等待、续传间隙）。 */
    @Volatile
    var running = false
        private set

    @Volatile
    private var lastTriggerAt = 0L

    /** 被节流的事件是否需要稍后补跑一次。 */
    private var debounceScheduled = false

    /** 服务正在跑时进来的显式请求，排队到下一批，不再静默丢弃。 */
    private val pending = TriggerQueue()

    /** 单次上限没传完时的连续续传轮数，防止异常场景下无限循环。 */
    private var chainRounds = 0

    /** 服务销毁时清掉所有延迟回调（节流补跑、空闲检查、续传）。 */
    fun cancelScheduled() {
        mainHandler.removeCallbacksAndMessages(null)
    }

    /** 停止本轮时清空排队中的显式请求；返回 true 表示确实清掉了内容。 */
    fun clearPending(): Boolean {
        if (pending.isEmpty) return false
        pending.clear()
        return true
    }

    /**
     * @param manual 本次是否为手动执行。手动时忽略每份任务配置的 Wi-Fi / 充电条件；
     *   自动事件（网络、相册、打开 App、定时任务、网络恢复等）仍受条件约束。
     */
    fun maybeRun(
        trigger: String,
        force: Boolean = false,
        profileIds: List<String> = emptyList(),
        forceAll: Boolean = false,
        manual: Boolean = false,
    ) {
        if (running) {
            // 自动事件（网络/相册变化）由调用方节流后丢弃即可；但用户或「打开 App」
            // 明确点名的请求不能丢，否则表现为"点了执行没反应"。
            if (force && profileIds.isEmpty()) {
                // 没有点名任务（整轮备份）时无处排队：本轮已经在跑的批次已覆盖全部
                // 自动任务，再来一轮纯属重复。
                logs.log("已有任务在运行，忽略一次整轮请求（$trigger）")
            } else if (force) {
                val queued = pending.offer(trigger, profileIds, forceAll, manual)
                // 排队结果要让界面看得见，否则用户以为点击没生效
                runCtl.setQueued(pending.pendingIds)
                logs.log(
                    if (queued) {
                        "已有任务在运行，${profileIds.size} 个请求已排队（$trigger）"
                    } else {
                        "请求已在队列中，忽略重复（$trigger）"
                    }
                )
            }
            return
        }

        // 用户主动点执行时重置续传计数；「继续上传」是内部续传，不重置
        if (force && trigger != TriggerPolicy.TRIGGER_CONTINUE) chainRounds = 0

        val now = System.currentTimeMillis()
        val elapsed = now - lastTriggerAt
        if (!force && elapsed < DEBOUNCE_MS) {
            // 关键事件（比如刚连上 Wi-Fi）可能正好落在上一次性事件的节流窗口内，
            // 直接丢弃会导致"回家了但没自动备份"。这里安排一次补跑。
            if (!debounceScheduled) {
                debounceScheduled = true
                mainHandler.postDelayed({
                    debounceScheduled = false
                    maybeRun("延迟补跑")
                }, DEBOUNCE_MS - elapsed + 500)
            }
            return
        }
        lastTriggerAt = now
        launch(trigger, profileIds, forceAll, manual)
    }

    /**
     * 起一批任务。[profileIds] 为空表示跑所有开启「自动备份」的任务。
     * 批次内串行执行，整批共用一次 `running` 窗口。
     */
    private fun launch(trigger: String, profileIds: List<String>, forceAll: Boolean, manual: Boolean) {
        running = true
        // 新批次开始：清掉上一批可能残留的手动停止标记，否则这一批第一份任务就会被跳过
        runCtl.clearStopLatch()
        scope.launch {
            try {
                synchronized(notifier.lock) {
                    notifier.beginBatchNotification()
                }
                if (profileIds.isEmpty()) {
                    runAll(trigger, manual)
                } else {
                    var executed = 0
                    for (id in profileIds) {
                        // 手动停止后不再启动剩余任务（批次级停止标记跨任务保持）
                        if (runCtl.isStopLatched) break
                        val outcome = runSingle(id, trigger, forceAll, manual)
                        if (outcome != null) executed++
                        if (outcome?.aborted == true || runCtl.isStopLatched) break
                    }
                    if (runCtl.isStopLatched && executed < profileIds.size) {
                        val left = profileIds.size - executed
                        logs.log("手动停止：其余 $left 个任务未执行")
                        notifier.updateNotification(
                            "已停止", "${runCtl.stopMessage()}（已执行 $executed 个任务）"
                        )
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                // 协程里未捕获的 Error（如 NoClassDefFoundError）会直接杀掉进程，
                // 表现为"闪退"，所以这里必须捕获 Throwable 而不是 Exception。
                logs.log("备份线程异常：${t.javaClass.name}")
                runCatching { notifier.updateNotification("备份异常", t.javaClass.simpleName) }
            } finally {
                running = false
                val hasPending = drainPending()
                // 一批跑完且没有排队：如果此时开关已关或网络已断开，服务就不该继续占后台。
                // 延迟几秒再判，给用户留一点看通知结果的时间。
                if (!hasPending) {
                    mainHandler.postDelayed({
                        if (!running) context.scheduler.evaluateIdle(context, "批次结束")
                    }, IDLE_CHECK_DELAY_MS)
                }
            }
        }
    }

    /** 跑完一批后执行排队中的请求；返回 true 表示还有批次在跑。 */
    private fun drainPending(): Boolean {
        val batch = pending.drain() ?: return false
        runCtl.clearQueued()
        logs.log("执行排队中的 ${batch.profileIds.size} 个任务（${batch.trigger}）")
        lastTriggerAt = System.currentTimeMillis()
        chainRounds = 0
        launch(batch.trigger, batch.profileIds, batch.forceAll, batch.manual)
        return true
    }

    private suspend fun runSingle(
        profileId: String,
        trigger: String,
        forceAll: Boolean,
        manual: Boolean,
    ): BackupEngine.Outcome? {
        val profile = try {
            ProfileStore(context).find(profileId)
        } catch (t: Throwable) {
            logs.log("读取任务配置失败：${t.javaClass.simpleName} ${t.message}")
            notifier.updateNotification("任务配置损坏", "已保留原文件与 .corrupt 副本，未覆盖写入")
            return null
        }
        if (profile == null) {
            logs.log("任务不存在：$profileId")
            notifier.updateNotification("任务不存在", "配置可能已被删除")
            return null
        }
        val connection = ConfigStore(context).loadConnection()
        val outcome = context.backupEngine.runProfile(
            context = context,
            profile = profile,
            connection = connection,
            trigger = trigger,
            forceAll = forceAll,
            checkTriggerConditions = TriggerPolicy.shouldCheckConditions(manual),
        ) { progress ->
            notifier.notifyProgress(progress.text())
        }
        notifier.updateNotification(
            if (outcome.aborted) "已停止" else BackupNotifier.statusTitle(outcome.status),
            outcome.message
        )
        continueIfNeeded(outcome, profileId, forceAll, manual)
        return outcome
    }

    /**
     * 单次上限没传完时继续跑下一批。
     *
     * 没有这段的话，`单次上限` 设成 3 就真的只能靠下一次网络事件推动，
     * 用户会觉得"点了执行却只传了 3 张就停了"。只有本轮确有进展才续传，
     * 连续空转（全部失败）时立即停下，避免死循环。
     *
     * 续传继承本轮的 [manual]，避免手动执行到一半被 Wi-Fi / 充电条件打断。
     */
    private fun continueIfNeeded(
        outcome: BackupEngine.Outcome,
        profileId: String?,
        forceAll: Boolean,
        manual: Boolean,
    ) {
        val progressed = outcome.uploaded > 0 || outcome.skipped > 0
        if (!outcome.aborted && !runCtl.isStopLatched && outcome.deferred == 0 &&
            outcome.remaining > 0 && progressed && chainRounds < MAX_CHAIN_ROUNDS
        ) {
            chainRounds++
            logs.log("还剩 ${outcome.remaining} 项，2 秒后继续（第 $chainRounds 轮）")
            mainHandler.postDelayed({
                maybeRun(
                    TriggerPolicy.TRIGGER_CONTINUE,
                    force = true,
                    profileIds = listOfNotNull(profileId),
                    forceAll = forceAll,
                    manual = manual,
                )
            }, 2_000L)
        } else {
            chainRounds = 0
        }
    }

    private suspend fun runAll(trigger: String, manual: Boolean) {
        val outcomes = context.backupEngine.runAuto(
            context,
            trigger,
            checkTriggerConditions = TriggerPolicy.shouldCheckConditions(manual),
        ) { progress ->
            notifier.notifyProgress(progress.text())
        }
        if (outcomes.isEmpty()) {
            notifier.updateNotification("自动备份待命", "没有开启自动备份的任务")
            return
        }
        val uploaded = outcomes.sumOf { it.uploaded }
        val failed = outcomes.sumOf { it.failed }
        val skippedFiles = outcomes.sumOf { it.skipped }
        val skippedTasks = outcomes.count { it.status == BackupStatus.SKIPPED }
        val remaining = outcomes.sumOf { it.remaining }
        val progressed = uploaded + outcomes.sumOf { it.skipped } > 0
        val aborted = outcomes.any { it.aborted } || runCtl.isStopLatched
        val deferred = outcomes.sumOf { it.deferred }
        val text = if (aborted) {
            // 已停止时剩余任务不会再跑，直接说明执行到哪，避免看起来像「跑完了」
            "已中止本轮（已执行 ${outcomes.size} 个任务）"
        } else buildString {
            append("${outcomes.size} 个任务")
            if (uploaded > 0) append("，上传 $uploaded 项")
            if (failed > 0) append("，失败 $failed 项")
            if (skippedFiles > 0) append("，跳过 $skippedFiles 项")
            if (skippedTasks > 0) append("，$skippedTasks 个未执行")
        }
        notifier.updateNotification(
            if (aborted) "已停止" else if (failed > 0) "备份部分失败" else "备份完成",
            text
        )
        if (!aborted && deferred == 0 && remaining > 0 && progressed && chainRounds < MAX_CHAIN_ROUNDS) {
            chainRounds++
            logs.log("还剩 $remaining 项，2 秒后继续（第 $chainRounds 轮）")
            mainHandler.postDelayed({
                maybeRun(TriggerPolicy.TRIGGER_CONTINUE, force = true, manual = manual)
            }, 2_000L)
        } else {
            chainRounds = 0
        }
    }

    companion object {
        private const val DEBOUNCE_MS = 20_000L

        /** 续传轮数上限：配合单次上限，最多 100 轮后交还给下一次网络/定时触发。 */
        private const val MAX_CHAIN_ROUNDS = 100

        /** 批次结束后延迟这么久再判「是否该自停」，留出看通知结果的时间。 */
        internal const val IDLE_CHECK_DELAY_MS = 5_000L
    }
}
