package com.dsh.photobak.ui.main

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import com.dsh.photobak.appContainer
import com.dsh.photobak.backup.BackupService
import com.dsh.photobak.backup.ScheduleWorker
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.CorruptDataException
import com.dsh.photobak.data.DedupPendingStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.domain.run.RunGateDecision
import com.dsh.photobak.ui.FileLogActivity
import com.dsh.photobak.ui.HistoryActivity
import com.dsh.photobak.ui.ProfileActivity
import com.dsh.photobak.ui.VerifyActivity

/**
 * 首页各处对话框：从 MainActivity 抽出的协作类。
 * 弹窗时机与文案（C2 逐字不变）都在这里；副作用（保存/启动/跳转）走 [host]。
 */
class MainDialogs(
    private val activity: ComponentActivity,
    private val profileStore: ProfileStore,
    private val runCtl: RunCoordinator,
    private val vm: MainViewModel,
    private val host: MainHost,
) {

    private val logs get() = activity.appContainer.logs

    fun showDialog(title: String, message: String) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show()
    }

    /**
     * 去重安全闸的首页确认：被拦下的批量清理计划会在首页弹出说明，用户确认后才真正执行。
     * 运行中不打扰；等本轮结束事件触发时再检查。
     */
    fun checkPendingDedup() {
        if (vm.dedupDialogShowing || runCtl.live.value != null) return
        val profiles = try {
            profileStore.list()
        } catch (e: CorruptDataException) {
            return
        }
        val store = DedupPendingStore(activity, logs::log)
        val pending = store.loadValid(profiles) ?: return
        val profile = profiles.firstOrNull { it.id == pending.profileId } ?: return

        vm.dedupDialogShowing = true
        AlertDialog.Builder(activity)
            .setTitle("去重安全确认")
            .setMessage(store.describe(pending, profile.dedupRecycle))
            .setCancelable(false)
            .setPositiveButton("确认清理 ${pending.deleteCount} 项") { _, _ ->
                vm.dedupDialogShowing = false
                store.approve(pending.profileId, pending.deleteCount)
                logs.log("用户已确认去重清理 ${pending.deleteCount} 项（${pending.profileName}），开始执行")
                host.guarded(RunGateDecision.Entry.SINGLE) {
                    BackupService.startProfile(activity, pending.profileId)
                    host.toast("已确认，开始清理重复副本")
                }
            }
            .setNegativeButton("暂不清理") { _, _ ->
                vm.dedupDialogShowing = false
                store.clearPending()
                logs.log("用户选择暂不清理重复副本（${pending.profileName}），本轮不删除任何文件")
                host.toast("已暂不清理；下次执行时重新评估")
            }
            .setOnDismissListener { vm.dedupDialogShowing = false }
            .show()
    }

    /** 卡片右上角「更多」：对齐 NasCabOS 的操作菜单。 */
    fun openProfileMenu(profile: BackupProfile) {
        val actions = arrayOf(
            "上传新增文件（增量）",
            "上传全部文件（忽略索引）",
            "校验备份（检查远端完整性）",
            "编辑任务",
            "查看备份记录",
            "查看文件上传记录",
            "删除任务",
        )
        AlertDialog.Builder(activity)
            .setTitle(profile.name.ifBlank { "未命名任务" })
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> host.runProfileNow(profile.id, full = false)
                    1 -> host.runProfileNow(profile.id, full = true)
                    2 -> activity.startActivity(VerifyActivity.intent(activity, profile.id))
                    3 -> activity.startActivity(ProfileActivity.newIntent(activity, profile.id))
                    4 -> activity.startActivity(Intent(activity, HistoryActivity::class.java))
                    5 -> activity.startActivity(FileLogActivity.forProfile(activity, profile.id))
                    6 -> confirmDelete(profile)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 「上传全部文件（忽略索引）」的确认弹窗；确认后回调 [onStart]。 */
    fun runFullConfirm(profile: BackupProfile, busy: Boolean, onStart: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("上传全部文件")
            .setMessage(
                "将忽略增量索引，把相册/目录里的每个文件都按「${profile.conflict.label}」策略重新处理一遍。\n\n" +
                    "已经上传过的文件如果选择「覆盖」，会被重新上传。" +
                    if (busy) "\n\n当前有任务正在执行，本次请求会排在其后开始。" else ""
            )
            .setPositiveButton("开始") { _, _ -> onStart() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDelete(profile: BackupProfile) {
        val running = runCtl.live.value?.profileId == profile.id
        AlertDialog.Builder(activity)
            .setTitle("删除任务")
            .setMessage(
                if (running) {
                    "「${profile.name.ifBlank { "未命名任务" }}」正在执行中。删除后本次执行仍会继续到结束（不会被中断），" +
                        "历史记录里会保留这一次的结果。\n\n确定删除？"
                } else {
                    "确定删除「${profile.name.ifBlank { "未命名任务" }}」？已备份的文件不会被删除。"
                }
            )
            .setPositiveButton("删除") { _, _ ->
                try {
                    profileStore.delete(profile.id)
                } catch (t: Throwable) {
                    logs.log("删除任务失败：${t.javaClass.simpleName} ${t.message}")
                    host.toast("删除失败：任务配置无法写入，请检查存储空间")
                    return@setPositiveButton
                }
                logs.log(
                    if (running) "任务已删除（执行中的这一轮会继续跑完）：${profile.name}"
                    else "任务已删除：${profile.name}"
                )
                runCatching { ScheduleWorker.ensureScheduled(activity) }
                host.onProfilesChanged()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
