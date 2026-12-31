package com.dsh.photobak.util

/**
 * 日志增量计算。
 *
 * [com.dsh.photobak.core.log.LogStore] 每次推送的是「最近 N 行的全量列表」，
 * 界面要把它渲染到一个可滚动的 TextView 里。若每次都整体 setText，
 * 滚动位置会被打回顶部，再被拽回底部——备份时每秒几行，看起来就是日志框
 * 在反复上下滑动。所以这里只算出「新增了哪几行」，让界面 append。
 *
 * 用「已渲染的最后一行」当锚点：只要它还在新列表里，锚点之后的都是新行。
 * 锚点被 500 行上限裁掉时无法增量（返回 null），由调用方整体重设。
 */
object LogDiff {

    /**
     * @param shown 已经渲染出来的行（可能比 LogStore 的列表更长，因为界面自己留得更多）
     * @param incoming LogStore 刚推送的全量列表
     * @return 需要追加的行；返回 null 表示必须整体重设
     */
    fun delta(shown: List<String>, incoming: List<String>): List<String>? {
        if (incoming.isEmpty()) return null
        if (shown.isEmpty()) return incoming

        val anchor = shown.last()
        // 用 lastIndexOf：日志可能在同一秒出现完全相同的行，
        // 取最后一次出现才不会把已有内容再追加一遍。
        val index = incoming.lastIndexOf(anchor)
        if (index < 0) return null
        if (index == incoming.lastIndex) return emptyList()
        return incoming.subList(index + 1, incoming.size)
    }
}
