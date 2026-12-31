package com.dsh.photobak.ui.main

import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.dsh.photobak.backup.BackupService
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.CorruptDataException
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.domain.run.RunGateDecision
import com.dsh.photobak.scheduler
import com.dsh.photobak.util.RunSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 首页三个执行入口（打开 App 自动执行 / 立即执行 / 一键执行）：
 * 从 MainActivity 抽出的协作类。
 *
 * 所有执行入口的统一门禁：先探测服务器可达性，不可达就提示且不启动服务（不写历史）。
 * 探测在 IO 线程做（445 端口、1.5 秒超时，带 30 秒 TTL 缓存），主线程只等结果。
 * 用户口径是"没连到服务器就完全不执行"，所以三个入口都必须过这一关，
 * 不再是"跑了然后全部跳过"。
 */
class MainRunEntries(
    private val activity: ComponentActivity,
    private val store: ConfigStore,
    private val profileStore: ProfileStore,
    private val runCtl: RunCoordinator,
    private val dialogs: MainDialogs,
    private val host: MainHost,
    private val readInput: () -> SmbConnection,
) {

    fun guarded(entry: RunGateDecision.Entry, action: () -> Unit) {
        activity.lifecycleScope.launch {
            val reachable = withContext(Dispatchers.IO) {
                activity.scheduler.isReachable(activity)
            }
            val decision = RunGateDecision.decide(reachable, entry)
            if (!decision.allowed) {
                host.toast(decision.message)
                host.log(decision.message)
                return@launch
            }
            action()
        }
    }

    /**
     * 首页「一键执行」：把当前所有有效且开启了自动备份的任务合并成一次请求。
     *
     * 和「打开 App 自动执行」一样走 [BackupService.startBatch]——逐份 startProfile
     * 会在服务已开跑时被丢弃，一键执行尤其容易踩到（任务多时几乎必现）。
     * 手动点击属于显式请求，不受网络门禁拦截：连不上服务器也会留下失败记录，
     * 用户能立刻看到反馈，而不是点了没反应。
     */
    fun runAllEnabledNow() {
        val connection = readInput()
        if (!connection.isValid) {
            host.toast("请先填写并保存 SMB 连接信息")
            return
        }
        store.saveConnection(connection)

        val targets = try {
            RunSelection.enabled(profileStore.list())
        } catch (e: CorruptDataException) {
            host.reportCorrupt("任务配置", e)
            return
        }
        if (targets.isEmpty()) {
            host.toast("没有已开启自动备份的有效任务，请先在任务卡片上打开开关")
            return
        }

        val busy = runCtl.live.value != null
        guarded(RunGateDecision.Entry.BATCH) {
            BackupService.startBatch(activity, targets.map { it.id }, BackupService.TRIGGER_RUN_ALL)
            val message = MainViewModel.batchText(targets.size, busy)
            host.toast(message)
            host.log(message)
        }
    }

    /**
     * 「打开 App 时自动执行」。
     *
     * 按**前台会话**触发：每次从后台回到前台跑一次，同一次会话内（旋转、从编辑页返回、
     * 开关屏）不重复跑。会话号记在 [vm]（MainViewModel），旋转重建也不会丢。
     * 一批任务合并成一次请求发给服务：逐个 startProfile 会在服务已经开跑时被丢弃。
     */
    fun runAutoOnOpen(vm: MainViewModel) {
        val session = (activity.application as com.dsh.photobak.App).foregroundSession
        if (session == vm.handledSession) return
        vm.handledSession = session

        val profiles = try {
            profileStore.list().filter { it.isValid && (it.autoOnOpen || it.autoEnabled) }
        } catch (e: CorruptDataException) {
            host.reportCorrupt("任务配置", e)
            return
        }
        if (profiles.isEmpty()) return

        guarded(RunGateDecision.Entry.APP_OPEN) {
            BackupService.startBatch(activity, profiles.map { it.id }, BackupService.TRIGGER_ON_APP_OPEN)
            host.log(
                "打开 App 自动执行 ${profiles.size} 个任务：" +
                    profiles.joinToString("、") { it.name }
            )
        }
    }

    fun runProfileNow(profileId: String, full: Boolean = false) {
        val connection = readInput()
        if (!connection.isValid) {
            host.toast("请先填写并保存 SMB 连接信息")
            return
        }
        store.saveConnection(connection)

        val profile = try {
            profileStore.find(profileId)
        } catch (e: CorruptDataException) {
            host.reportCorrupt("任务配置", e)
            return
        }
        if (profile == null || !profile.isValid) {
            host.toast("任务缺少备份源，请先编辑任务选择相册或目录")
            return
        }

        val running = runCtl.live.value
        if (running?.profileId == profileId) {
            host.toast(MainViewModel.duplicateRunText(profile.name, running.paused))
            return
        }
        val busy = running != null

        if (full) {
            dialogs.runFullConfirm(profile, busy) {
                guarded(RunGateDecision.Entry.SINGLE) {
                    BackupService.startProfile(activity, profileId, full = true)
                    host.toast(MainViewModel.queueText(profile.name, busy))
                    host.log(MainViewModel.queueText(profile.name, busy))
                }
            }
            return
        }

        guarded(RunGateDecision.Entry.SINGLE) {
            BackupService.startProfile(activity, profileId)
            host.toast(MainViewModel.queueText(profile.name, busy))
            host.log(MainViewModel.queueText(profile.name, busy))
        }
    }
}
