package com.dsh.photobak.ui.profile

/**
 * 新建/编辑任务页协作类（[ProfilePickers] / [ScheduleDialog]）回调 Activity 的出口。
 */
interface ProfileHost {

    /** 写进首页日志区（与 logcat 同路）。 */
    fun log(message: String)

    /** 短提示。 */
    fun toast(message: String)

    /** 源选择变化后刷新源展示区。 */
    fun refreshSourceViews()

    /** 远程目录变化后刷新远程展示区。 */
    fun refreshRemoteViews()

    /** Wi-Fi 绑定变化后刷新 Wi-Fi 展示区。 */
    fun refreshWifiViews()

    /** Wi-Fi 绑定变化后延迟一帧刷新（权限 launcher 回调沿用原实现的 post 语义）。 */
    fun refreshWifiViewsPost()

    /** 定时窗口被应用（含把"启用定时"开关勾上）后刷新展示区。 */
    fun onScheduleApplied()
}
