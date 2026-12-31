package com.dsh.photobak.ui.main

import android.view.View
import android.widget.TextView
import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.ui.StatusCardText
import com.dsh.photobak.util.text
import com.google.android.material.progressindicator.LinearProgressIndicator

/**
 * 首页顶部状态卡（标题 / 详情 / 运行控件）：从 MainActivity 抽出的渲染组件。
 *
 * 运行控件（暂停/继续/停止按钮 + 进度条）空闲时隐藏但保留占位，
 * 避免卡片在开始/结束时高度跳动。标题与详情文案的决策见 [StatusCardText]
 * 与 [MainViewModel.topRunTitle]。
 */
class StatusCards(
    private val title: TextView,
    private val detail: TextView,
    private val btnPause: TextView,
    private val btnStop: TextView,
    private val progress: LinearProgressIndicator,
) {

    /** 有任务在跑：标题 + 实时详情 + 运行控件可见。 */
    fun showRunning(live: RunState) {
        title.text = MainViewModel.topRunTitle(live)
        detail.text = live.text()
        bindControls(live)
    }

    /** 空闲：隐藏运行控件（保留占位）。详情标题由调用方按历史数据继续填写。 */
    fun showIdleControls() = bindControls(null)

    /** 历史记录损坏时的标题（详情统一说明数据未丢失）。 */
    fun showCorrupt(titleText: String) {
        title.text = titleText
        detail.text = "原文件与 .corrupt 副本已保留，未被覆盖为空数据"
    }

    /** 没有任何备份记录：按任务数区分提示（见 [StatusCardText.noHistory]）。 */
    fun showNoHistory(titleText: String, detailText: String) {
        title.text = titleText
        detail.text = detailText
    }

    /** 有历史记录：标题"上次备份 xx"，详情"任务 · 结果 · 消息"。 */
    fun showLast(record: BackupRecord) {
        title.text = StatusCardText.lastRunTitle(record.startedAt)
        detail.text = StatusCardText.lastRunDetail(record)
    }

    /**
     * 顶部状态卡的运行控件：运行中显示进度条与「暂停 / 继续」按钮，空闲时隐藏但保留占位，
     * 避免卡片在开始/结束时高度跳动。标题与详情文案由调用方设置。
     */
    private fun bindControls(live: RunState?) {
        if (live == null) {
            btnPause.visibility = View.INVISIBLE
            btnStop.visibility = View.INVISIBLE
            progress.visibility = View.INVISIBLE
            return
        }
        val paused = live.paused
        btnPause.visibility = View.VISIBLE
        btnPause.text = if (paused) "继续" else "暂停"
        btnStop.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        // 暂停时冻结不确定进度动画，与任务卡保持一致
        progress.isIndeterminate = !live.hasPercent && !paused
        if (live.hasPercent) progress.setProgressCompat(live.percent, false)
    }
}
