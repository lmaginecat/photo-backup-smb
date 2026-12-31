package com.dsh.photobak.ui.main

import com.dsh.photobak.util.LogDiff

/**
 * 首页日志区的「已渲染内容」缓冲。
 *
 * 从 MainActivity 抽出的纯 Kotlin 状态（无 Android 依赖）：首页日志框采用增量渲染——
 * 只 append 新增的行（append 不会改变滚动位置），渲染超过上限才整体重设一次并还原
 * 滚动位置。这里管理「已经渲染了哪些行、对应的拼接文本」，View 侧只负责把返回的
 * 字符串写进 TextView、按需滚动。
 *
 * 抽成独立类的动机：
 * - 状态与视图分离后可以 JVM 直测（增量判断、截断阈值、文本拼接）；
 * - 放进 [MainViewModel] 后旋转屏幕重建 Activity 不再丢「已渲染行」，
 *   重建后接着旧内容增量 append，而不是从空缓冲全量重设一遍。
 */
class LogBuffer {

    /** 已经渲染进日志框的行（可能比 LogStore 的列表更长，这里自己留得更多）。 */
    private val shown = ArrayList<String>()

    /** 上述行的拼接文本；append 时直接续写，rebuild 时整体替换。 */
    private val textBuilder = StringBuilder()

    /** 当前已渲染的行数。 */
    val size: Int get() = shown.size

    /**
     * 计算本轮需要追加的行。
     * 返回 null 表示无法增量（锚点被裁掉），调用方应改走 [rebuild]。
     */
    fun appendable(incoming: List<String>): List<String>? =
        LogDiff.delta(shown, incoming)

    /**
     * 把新增行并入缓冲，返回需要 `TextView.append(...)` 的文本块。
     * 必须先用 [appendable] 确认可增量后再调用。
     */
    fun append(fresh: List<String>): String {
        if (fresh.isEmpty()) return ""
        val chunk = fresh.joinToString("\n", prefix = if (textBuilder.isEmpty()) "" else "\n")
        shown.addAll(fresh)
        textBuilder.append(chunk)
        return chunk
    }

    /**
     * 用给定的行整体替换缓冲内容，返回要整行写进 TextView 的文本。
     * 调用方负责先记录滚动位置、写入后再还原。
     */
    fun rebuild(lines: List<String>): String {
        shown.clear()
        shown.addAll(lines)
        textBuilder.setLength(0)
        textBuilder.append(lines.joinToString("\n"))
        return textBuilder.toString()
    }

    /** 是否超过渲染上限、需要整体重设。 */
    fun shouldCompact(kept: Int): Boolean = shown.size > kept

    /** 整体重设时保留的后半段行数（与 v1 行为一致：上限 2000 → 重设为最近 1000 行）。 */
    fun compacted(kept: Int): List<String> = shown.takeLast(kept / 2)

    /** 清空（LogStore 推送了空列表）。 */
    fun clear() {
        shown.clear()
        textBuilder.setLength(0)
    }
}
