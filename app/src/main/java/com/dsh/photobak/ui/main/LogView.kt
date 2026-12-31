package com.dsh.photobak.ui.main

import android.widget.TextView
import androidx.core.widget.NestedScrollView
import android.view.MotionEvent

/**
 * 首页日志区的渲染与手势：从 MainActivity 抽出的 View 组件。
 *
 * 增量渲染策略（渲染数据管理见 [LogBuffer]，增量计算见 LogDiff）：
 *
 * 旧写法每来一行就 `tvLog.text = 全量` + `fullScroll(底)`。整体 setText 会把
 * 滚动位置打回顶部，紧接着又被迫拉到底——备份时一秒好几行日志，看上去就是
 * 日志框在反复上下滑动；用户想上滑看历史，也会被不停拽回底部。
 *
 * 现在：
 * - 只 append 新增的行（append 不会改变滚动位置）；
 * - 只有当用户本来就停在底部时才跟随到底，手动上滑期间完全不打扰；
 * - 渲染超过 [keptLines] 行才整体重设一次，并还原滚动位置。
 */
class LogView(
    private val scroll: NestedScrollView,
    private val textView: TextView,
    private val vm: MainViewModel,
    private val keptLines: Int = 2000,
) {

    /**
     * 日志框的跟随策略：手指一碰就不再抢滚动位置，等他自己滚回底部再恢复跟随。
     * 单纯按「追加时是否在底部」判断会踩到滑动中间帧，把用户刚翻上去的位置又拽下来。
     */
    fun bindGestures() {
        scroll.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> vm.followLogTail = false
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    vm.followLogTail = !scroll.canScrollVertically(1)
            }
            false
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            if (!scroll.canScrollVertically(1)) vm.followLogTail = true
        }
    }

    fun render(lines: List<String>) {
        if (lines.isEmpty()) {
            vm.logBuffer.clear()
            textView.text = ""
            return
        }

        val stickToBottom = vm.followLogTail
        val delta = vm.logBuffer.appendable(lines)

        if (delta == null) {
            rebuild(lines)
        } else {
            val chunk = vm.logBuffer.append(delta)
            if (chunk.isNotEmpty()) textView.append(chunk)
        }

        if (vm.logBuffer.shouldCompact(keptLines)) {
            rebuild(vm.logBuffer.compacted(keptLines))
        }

        if (stickToBottom) {
            // 只滚日志框自己。用 fullScroll 会顺带向外层 svPage 请求"把这块露出来"，
            // 备份时日志几百毫秒一条，整页就会被一行行地往下拽——用户正在看的任务卡片
            // 会自己滑走，看起来就像"执行中的任务在抢界面"。scrollTo 是纯局部的。
            scroll.post {
                val content = scroll.getChildAt(0)?.height ?: return@post
                scroll.scrollTo(0, (content - scroll.height).coerceAtLeast(0))
            }
        }
    }

    private fun rebuild(lines: List<String>) {
        val offset = scroll.scrollY
        textView.text = vm.logBuffer.rebuild(lines)
        scroll.post { scroll.scrollTo(0, offset) }
    }
}
