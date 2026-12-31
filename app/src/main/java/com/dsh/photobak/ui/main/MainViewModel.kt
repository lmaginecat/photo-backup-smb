package com.dsh.photobak.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.dsh.photobak.core.state.RunState

/**
 * 首页的界面状态（v4-d 引入，替代 MainActivity 上一堆可变字段）。
 *
 * 收进来的是**跨旋转需要存活**的状态与纯决策函数：
 * - 前台会话号（「打开 App 自动执行」按会话触发，旋转/返回不能重复跑）；
 * - 各类"只弹一次 / 防连点"的防重入标记；
 * - 日志增量渲染缓冲（重建后接着旧内容 append，不再全量重设）；
 * - 日志跟随到底部的手势状态。
 *
 * View 绑定表（runningItems）与渲染逻辑不在这里——ViewModel 不持 View。
 * 文案函数全部是静态纯函数，JVM 直测（RK-01）。
 */
class MainViewModel : ViewModel() {

    /** 已经处理过「打开 App 自动执行」的前台会话号；-1 保证首次进入也会执行。 */
    var handledSession = -1

    /** 数据文件损坏的提示只弹一次，避免每次重建/回到首页都重复弹出。 */
    var corruptNotified = false

    /** 去重安全确认弹窗是否正在显示，避免 onResume 重入叠出多个对话框。 */
    var dedupDialogShowing = false

    /** 局域网扫描进行中标记，防连点重复扫描。 */
    var scanningLan = false

    /**
     * 日志是否跟随到底部。
     *
     * 不能在每次追加时现算 `canScrollVertically(1)`：采样可能落在用户滑动的中间帧，
     * 那一刻还在底部，于是把用户刚翻上去的位置又拽回底部。改成用触摸/滚动事件维护。
     */
    var followLogTail = true

    /** 当前被高亮成"执行中"的卡片；null 表示没有。只在变化时改描边，避免每 150ms 重绘。 */
    var highlightedRunningId: String? = null

    /** 日志区"已渲染行"缓冲（纯数据，旋转重建后接续增量渲染）。 */
    val logBuffer = LogBuffer()

    companion object {

        /**
         * 执行中再点别的任务不是"被拒绝"，而是排队——把这件事说清楚，
         * 否则用户点完看到卡片没变化，会以为按钮坏了。
         */
        fun queueText(name: String, busy: Boolean): String =
            if (busy) "「$name」已加入队列，当前任务结束后开始（不影响正在执行的任务）"
            else "「$name」已开始，进度见通知与日志"

        /** 一键执行后的提示文案：区分"排队"与"直接开始"。 */
        fun batchText(count: Int, busy: Boolean): String =
            if (busy) {
                "「$count 个任务」已加入队列，当前任务结束后开始（不影响正在执行的任务）"
            } else {
                "已开始执行 $count 个任务，进度见通知与日志"
            }

        /** 任务已在跑时又点了一次"立即执行"的提示。 */
        fun duplicateRunText(name: String, paused: Boolean): String =
            if (paused) {
                "「$name」已暂停，请先点击任务卡上的「继续」恢复执行"
            } else {
                "「$name」正在执行中，无需重复启动"
            }

        /** 顶部状态卡在任务运行中的标题（applyLive 与 refreshStatus 共用，避免两处文案漂移）。 */
        fun topRunTitle(live: RunState): String =
            if (live.paused) "已暂停：${live.profileName}" else "正在备份：${live.profileName}"

        /** ViewModel 工厂：无依赖，直接构造。 */
        fun factory(): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = MainViewModel() as T
        }
    }
}
