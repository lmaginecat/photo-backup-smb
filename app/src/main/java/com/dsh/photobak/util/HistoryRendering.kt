package com.dsh.photobak.util

import com.dsh.photobak.data.BackupRecord

/**
 * 历史页渲染策略：纯 JVM，决定"一次渲染多少条"以及"视图缓存如何复用"。
 *
 * 背景：真机上有 394 条历史记录，旧实现每次进入页面/切 Tab 都在主线程
 * inflate 394 个卡片（每卡 6 个 TextView）+ 读 178KB JSON，跳帧 100+ 帧。
 * 这里把"首屏条数"和"增量步长"定成不依赖 Android 的策略，便于单测。
 */
object HistoryRendering {
    /** 首屏先渲染这么多条；剩下的等用户点「加载更多」，避免一次性 inflate 几百个视图。 */
    const val INITIAL_LIMIT = 50

    /** 每次「加载更多」追加的条数。 */
    const val PAGE_SIZE = 50

    /**
     * 当前应该显示的条数。
     * [loadedCount] 为已经点过几次「加载更多」之外的基础条数，
     * 这里直接用 [INITIAL_LIMIT] + 页数 × [PAGE_SIZE] 计算，纯函数便于验证边界。
     */
    fun visibleLimit(pagesLoaded: Int): Int =
        INITIAL_LIMIT + maxOf(0, pagesLoaded) * PAGE_SIZE

    /** 是否还需要显示「加载更多」按钮。 */
    fun hasMore(totalCount: Int, visibleLimit: Int): Boolean = totalCount > visibleLimit

    /**
     * 视图缓存键：用记录 id（不是列表下标）。
     * 新记录插入头部时下标全变，用 id 才能保证缓存的 view 仍对应同一条记录。
     */
    fun cacheKey(record: BackupRecord): String = record.id
}
