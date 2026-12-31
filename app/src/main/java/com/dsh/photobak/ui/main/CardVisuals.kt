package com.dsh.photobak.ui.main

import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.ui.CardLayout
import com.dsh.photobak.util.text

/**
 * 任务卡片的视觉决策（纯函数，JVM 可测）。
 *
 * 从 MainActivity.applyLive 抽出的核心规则——三种状态的视觉区分：
 * - **执行中**：徽标「执行中」+ 主色描边 + 进度条，按钮锁成"上传中 xx%"；
 * - **排队中**：徽标「排队中」+ 橙色状态，按钮"排队中…"，但卡片仍可点开编辑；
 * - **其它**：完全可操作，立即执行/编辑/查看记录都不受执行中的任务影响。
 *
 * 后两条就是"执行任务不再独占界面"的落点——除了正在跑的那一份，其它卡片
 * 一律保持可交互，不需要等它结束。
 *
 * [Visual] 只描述"这张卡应该长什么样"；把它写到 View 上（含 restoreIdle 这类
 * 依赖 tag 数据的回填）是渲染器（Activity / ProfileCards）的职责。
 */
object CardVisuals {

    /** 一张任务卡在某一刻的完整视觉描述。 */
    data class Visual(
        /** 三个条件槽位的显隐契约（见 [CardLayout]，只用 VISIBLE/INVISIBLE）。 */
        val state: CardLayout.State,
        /** 状态行（tvState）文案。 */
        val stateText: String,
        /** 状态行颜色。 */
        val stateColor: Int,
        /** 右上角徽标文案。 */
        val badgeText: String,
        /** 徽标颜色。 */
        val badgeColor: Int,
        /** 主按钮文案。 */
        val buttonText: String,
        /** 主按钮是否可点。 */
        val buttonEnabled: Boolean,
        /** 是否把配置摘要（tvMeta）还原成 tag 里存的摘要——运行/排队时不再显示"上次 xx"。 */
        val resetMeta: Boolean,
        /** 进度文本（tvRun）；null 表示不动这个槽位。 */
        val runText: String?,
        /** 进度条不确定动画开关；null 表示不动进度条。 */
        val indeterminate: Boolean?,
        /** 进度条百分比；null 表示不动进度条。 */
        val percent: Int?,
    )

    /** 没有任何任务在跑时的卡片视觉。[queued] 表示这份配置在等下一轮批次。 */
    fun forNoLive(queued: Boolean): Visual = if (queued) {
        Visual(
            state = CardLayout.State.QUEUED,
            stateText = "排队中",
            stateColor = MainColors.QUEUED,
            badgeText = "排队中",
            badgeColor = MainColors.QUEUED,
            buttonText = "排队中…",
            buttonEnabled = false,
            resetMeta = false,
            runText = null,
            indeterminate = null,
            percent = null,
        )
    } else {
        Visual(
            state = CardLayout.State.DONE,
            stateText = "",
            stateColor = MainColors.GRAY,
            badgeText = "排队中",
            badgeColor = MainColors.QUEUED,
            buttonText = "立即执行",
            buttonEnabled = true,
            resetMeta = false,
            runText = null,
            indeterminate = null,
            percent = null,
        )
    }

    /** 正在执行的那张卡（active）。暂停时文案/颜色整体切到警示态并冻结进度动画。 */
    fun active(live: RunState): Visual {
        val paused = live.paused
        val accent = if (paused) MainColors.PAUSED else MainColors.RUNNING
        return Visual(
            state = CardLayout.State.RUNNING,
            stateText = if (paused) "已暂停" else "备份中",
            stateColor = accent,
            badgeText = if (paused) "已暂停" else "执行中",
            badgeColor = accent,
            buttonText = if (paused) "继续" else "暂停",
            buttonEnabled = true,
            resetMeta = true,
            runText = live.text(),
            indeterminate = !live.hasPercent && !paused,
            percent = if (live.hasPercent) live.percent else null,
        )
    }

    /** 有任务在跑、这张卡在队列里等待。 */
    fun pending(): Visual = Visual(
        state = CardLayout.State.QUEUED,
        stateText = "排队中",
        stateColor = MainColors.QUEUED,
        badgeText = "排队中",
        badgeColor = MainColors.QUEUED,
        buttonText = "排队中…",
        buttonEnabled = false,
        resetMeta = true,
        runText = null,
        indeterminate = null,
        percent = null,
    )

    /** 有任务在跑、这张卡与本轮无关，保持完全可操作。 */
    fun idle(): Visual = Visual(
        state = CardLayout.State.IDLE,
        stateText = "",
        stateColor = MainColors.GRAY,
        badgeText = "排队中",
        badgeColor = MainColors.QUEUED,
        buttonText = "立即执行",
        buttonEnabled = true,
        resetMeta = false,
        runText = null,
        indeterminate = null,
        percent = null,
    )
}
