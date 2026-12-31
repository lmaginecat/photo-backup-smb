package com.dsh.photobak.ui.main

import android.app.Activity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import com.dsh.photobak.backup.BackupService
import com.dsh.photobak.backup.ScheduleWorker
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.CorruptDataException
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.databinding.ItemProfileBinding
import com.dsh.photobak.ui.CardLayout
import com.dsh.photobak.ui.ProfileCardText
import com.dsh.photobak.util.BackupState
import com.google.android.material.color.MaterialColors

/**
 * 首页任务卡片的构建与运行态渲染：从 MainActivity 抽出的 View 组件。
 *
 * [MainViewModel] 承担跨旋转状态（含高亮卡 id），本类只负责把状态写到 View 上。
 * 点击/开关行为通过回调交回 Activity（保存配置、启动执行等副作用不在这里）。
 */
class ProfileCards(
    private val activity: Activity,
    private val root: LinearLayout,
    private val emptyView: TextView,
    private val pageScroll: NestedScrollView,
    private val runCtl: RunCoordinator,
    private val store: ConfigStore,
    private val profileStore: ProfileStore,
    private val vm: MainViewModel,
    private val host: MainHost,
    private val loadHistory: () -> List<BackupRecord>,
    private val onRunNow: (String) -> Unit,
    private val onMore: (BackupProfile) -> Unit,
) {

    /**
     * 任务卡片绑定表：备份进行中要按 150ms 刷新进度，不能每次都整页重建
     * （重建会重挂监听、打断滚动，还会把用户正在操作的开关闪一下）。
     */
    private val runningItems = LinkedHashMap<String, ItemProfileBinding>()

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    /** 重建整份任务列表（onResume / 数据变化 / 结束事件时调用）。 */
    fun render() {
        // 配置损坏时绝不能把"空列表"当成"没有任务"：明确报错，且不触发任何写回
        val profiles = try {
            profileStore.list()
        } catch (e: CorruptDataException) {
            host.reportCorrupt("任务配置", e)
            root.removeAllViews()
            runningItems.clear()
            emptyView.visibility = View.VISIBLE
            emptyView.text = "任务配置读取失败：文件已损坏\n原文件与 .corrupt 副本已保留，未被覆盖"
            return
        }
        val connection = store.loadConnection()
        val history = try {
            loadHistory()
        } catch (e: CorruptDataException) {
            host.reportCorrupt("备份记录", e)
            emptyList()
        }

        // 重建列表时内容高度会瞬间塌陷，NestedScrollView 会把 scrollY 夹到很小的值，
        // 表现为「备份跑完一次，页面自己跳回顶部」。记下位置，重建后还原。
        val pageOffset = pageScroll.scrollY

        root.removeAllViews()
        runningItems.clear()
        emptyView.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE

        profiles.forEach { profile ->
            val item = ItemProfileBinding.inflate(activity.layoutInflater, root, false)
            item.tvName.text = profile.name.ifBlank { "未命名任务" }
            item.tvSource.text = "源：${profile.displaySource}"
            item.tvTarget.text = "目标：${profile.targetText(connection)}"

            val last = history.firstOrNull { it.profileId == profile.id }
            val liveProfileId = runCtl.live.value?.profileId
            val stale = last != null && BackupState.isInterrupted(last, liveProfileId = liveProfileId)
            item.tvState.text = BackupState.label(last, liveProfileId = liveProfileId)
            item.tvState.setTextColor(
                if (stale) MainColors.GRAY else stateColor(last?.status)
            )
            // 记下原始状态：运行结束后（live 变 null 但列表还没重建）要能还原回来，
            // 否则卡片会一直挂着"备份中"，和顶部状态卡自相矛盾。
            item.tvState.tag = last
            item.root.tag = profile
            item.tvBadge.visibility = CardLayout.INVISIBLE

            // 配置摘要与"上次执行结果"分开存：任务跑起来时要把后半段让位给实时进度，
            // 否则会出现"上次 刚刚：进行中"这种自相矛盾的句子。
            val metaBase = ProfileCardText.base(profile)
            item.tvMeta.tag = metaBase
            item.tvMeta.text = ProfileCardText.meta(
                profile = profile,
                last = last,
                running = runCtl.live.value?.profileId == profile.id,
            )

            item.swAuto.isChecked = profile.autoEnabled
            item.swAuto.setOnCheckedChangeListener { _, checked ->
                handleAutoToggle(profile, checked)
            }

            item.btnRun.setOnClickListener { onRunClicked(profile) }
            item.btnMore.setOnClickListener { onMore(profile) }

            root.addView(item.root)
            runningItems[profile.id] = item
        }

        // 重建后立刻套用当前运行态：备份跑着的时候从编辑页返回，进度条不能丢
        vm.highlightedRunningId = null
        applyLive(runCtl.live.value)

        if (pageOffset > 0) {
            pageScroll.post { pageScroll.scrollTo(0, pageOffset) }
        }
    }

    /** 任务卡自动备份开关：写盘失败要以磁盘为准重建卡片，避免开关停在"看起来已生效"的状态。 */
    private fun handleAutoToggle(profile: BackupProfile, checked: Boolean) {
        try {
            profileStore.setAutoEnabled(profile.id, checked)
        } catch (t: Throwable) {
            host.log("自动备份开关保存失败：${t.javaClass.simpleName} ${t.message}")
            host.toast("保存失败：任务配置无法写入，请检查存储空间")
            render()
            return
        }
        host.log("任务「${profile.name}」自动备份：${if (checked) "开启" else "关闭"}")
        runCatching { ScheduleWorker.ensureScheduled(activity) }
        if (checked && !store.serviceEnabled) {
            host.toast("已加入自动备份，别忘了打开「启用后台自动备份」")
        }
    }

    private fun onRunClicked(profile: BackupProfile) {
        val live = runCtl.live.value
        if (live?.profileId == profile.id) {
            // 执行中的卡片按钮变成「暂停 / 继续」，不再只是不可点的状态文字
            if (live.paused) {
                BackupService.requestResume(activity)
            } else {
                BackupService.requestPause(activity)
            }
        } else {
            onRunNow(profile.id)
        }
    }

    /**
     * 把当前运行态套到所有卡片上（150ms 节流的进度流会高频触发本方法）。
     * 顶部状态卡的刷新由调用方处理；这里只管卡片。
     */
    fun applyLive(live: RunState?) {
        val queued = runCtl.queued.value

        if (live == null) {
            highlight(null)
            runningItems.forEach { (id, item) ->
                val pending = id in queued
                val v = CardVisuals.forNoLive(pending)
                applyCardSlots(item, v)
                item.tvBadge.text = v.badgeText
                item.tvBadge.setTextColor(v.badgeColor)
                item.btnRun.isEnabled = v.buttonEnabled
                item.btnRun.text = v.buttonText
                if (pending) {
                    item.tvState.text = v.stateText
                    item.tvState.setTextColor(v.stateColor)
                } else {
                    restoreIdle(item)
                }
            }
            return
        }

        runningItems.forEach { (id, item) ->
            val active = id == live.profileId
            val pending = !active && id in queued
            applyCardSlots(
                item,
                when {
                    active -> CardVisuals.active(live)
                    pending -> CardVisuals.pending()
                    else -> CardVisuals.idle()
                },
            )

            when {
                active -> renderActive(item, live)
                pending -> {
                    (item.tvMeta.tag as? String)?.let { item.tvMeta.text = it }
                    item.tvState.text = "排队中"
                    item.tvState.setTextColor(MainColors.QUEUED)
                    item.tvBadge.text = "排队中"
                    item.tvBadge.setTextColor(MainColors.QUEUED)
                    item.btnRun.isEnabled = false
                    item.btnRun.text = "排队中…"
                }

                else -> {
                    item.btnRun.isEnabled = true
                    item.btnRun.text = "立即执行"
                    restoreIdle(item)
                }
            }
        }
        highlight(live.profileId)
    }

    private fun renderActive(item: ItemProfileBinding, live: RunState) {
        val v = CardVisuals.active(live)
        (item.tvMeta.tag as? String)?.let { item.tvMeta.text = it }
        item.tvState.text = v.stateText
        item.tvState.setTextColor(v.stateColor)
        item.tvBadge.text = v.badgeText
        item.tvBadge.setTextColor(v.badgeColor)
        item.tvRun.text = v.runText
        // 暂停时冻结不确定进度动画，避免“已暂停”还在呼吸
        item.pbRun.isIndeterminate = v.indeterminate == true
        // 关闭进度动画：150ms 一次 setProgressCompat(..., true) 会持续插值重绘，
        // 视觉上像在呼吸；固定高度 + 无动画后卡片完全不跳。
        v.percent?.let { item.pbRun.setProgressCompat(it, false) }
        item.btnRun.isEnabled = v.buttonEnabled
        item.btnRun.text = v.buttonText
    }

    /**
     * 按 [CardLayout] 契约设置 3 个条件槽位的显隐。
     * 只用 VISIBLE / INVISIBLE，绝不用 GONE —— GONE 会让卡片在状态切换时少一截。
     */
    private fun applyCardSlots(item: ItemProfileBinding, v: CardVisuals.Visual) {
        val slots = CardLayout.slots(v.state)
        item.tvBadge.visibility = slots.badge
        item.pbRun.visibility = slots.progress
        item.tvRun.visibility = slots.runText
    }

    /** 把一张非活跃卡片恢复成"上次执行结果"，运行结束时也要能立刻回到这个状态。 */
    private fun restoreIdle(item: ItemProfileBinding) {
        val last = item.tvState.tag as? BackupRecord
        val liveProfileId = runCtl.live.value?.profileId
        val stale = last != null && BackupState.isInterrupted(last, liveProfileId = liveProfileId)
        item.tvState.text = BackupState.label(last, liveProfileId = liveProfileId)
        item.tvState.setTextColor(if (stale) MainColors.GRAY else stateColor(last?.status))
        val profile = item.root.tag as? BackupProfile ?: return
        item.tvMeta.text = ProfileCardText.meta(profile, last, running = false)
    }

    /** 只给正在执行的那张卡片加描边，且只在"谁是执行中"变化时改，避免高频重绘。 */
    private fun highlight(id: String?) {
        if (vm.highlightedRunningId == id) return
        vm.highlightedRunningId = id
        runningItems.forEach { (pid, item) ->
            val on = pid == id
            // 描边粗细恒定 1dp（与 XML 一致），只切颜色：1dp<->2dp 来回设会触发整卡重绘，
            // 观感上像边框在跳；主色 vs outline 的区分仍然保留。
            item.root.strokeWidth = dp(1)
            item.root.strokeColor = if (on) {
                MaterialColors.getColor(item.root, com.google.android.material.R.attr.colorPrimary)
            } else {
                MaterialColors.getColor(item.root, com.google.android.material.R.attr.colorOutline)
            }
        }
    }
}
