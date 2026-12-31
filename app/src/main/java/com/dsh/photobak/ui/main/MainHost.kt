package com.dsh.photobak.ui.main

import com.dsh.photobak.domain.run.RunGateDecision

/**
 * 首页协作类（[MainPermissions] / [ProfileCards] / [MainDialogs] / [MainRunEntries] 等）
 * 回调 Activity 的统一出口。避免协作类反向持有 Activity 类型，保持 ui 内单向依赖：
 * Activity → 协作类 → Host(=Activity 实现)。
 */
interface MainHost {

    /** 短提示。 */
    fun toast(message: String)

    /** 写进首页日志区（与 logcat 同路）。 */
    fun log(message: String)

    /** 统一执行门禁：探测服务器可达性后再放行（打开 App / 立即执行 / 一键执行共用）。 */
    fun guarded(entry: RunGateDecision.Entry, action: () -> Unit)

    /** 执行单个任务（任务卡片「立即执行」、更多菜单共用）。 */
    fun runProfileNow(profileId: String, full: Boolean)

    /** 任务列表数据变了：重建卡片 + 刷新顶部状态卡。 */
    fun onProfilesChanged()

    /** 数据文件损坏的统一提示（日志留细节，弹窗只提示一次）。 */
    fun reportCorrupt(what: String, error: Throwable)
}
