package com.dsh.photobak.ui

import com.dsh.photobak.core.state.RunState

/** 编辑页顶部那条"执行中"横幅的内容。 */
data class RunBanner(
    val title: String,
    val detail: String,
    val action: String,
)

/**
 * 编辑页的执行态横幅文案。
 *
 * 需求是「执行中的任务不再独占界面」：用户可以在别的任务跑着的时候进来改这一份。
 * 光"允许"不够，得让他一眼分清两件事——**正在跑的是谁**、**我正在改的是谁**，
 * 以及改完到底影响哪一次执行。三种情况分开写：
 *
 * - 改的就是正在跑的那份：本次执行用的是开始时的快照，保存不会打断它，改动下次生效；
 * - 改的是别的任务：两边互不影响，不需要等；
 * - 没有任务在跑：不显示横幅。
 */
object RunBannerText {

    fun of(live: RunState?, editingProfileId: String?): RunBanner? {
        if (live == null) return null
        val mine = editingProfileId != null && live.profileId == editingProfileId
        val state = if (live.paused) "已暂停" else "正在执行中"
        return if (mine) {
            RunBanner(
                title = "该任务${state}${progress(live)}",
                detail = if (live.paused) {
                    "已手动暂停，回首页或通知栏点「继续」恢复；保存的修改将在下次执行生效"
                } else {
                    "保存不会中断本次执行（本轮按开始时的配置跑完），修改将在下次执行生效"
                },
                action = "查看进度 ›",
            )
        } else {
            RunBanner(
                title = "「${live.profileName}」${state}${progress(live)}",
                detail = if (live.paused) {
                    "该任务已手动暂停，可回首页或通知栏点「继续」；编辑保存本任务不会影响它"
                } else {
                    "编辑并保存本任务不会影响它，无需等待"
                },
                action = "查看进度 ›",
            )
        }
    }

    private fun progress(live: RunState): String = when {
        live.phase == RunState.Phase.UPLOAD && live.total > 0 -> " · ${live.index}/${live.total}"
        else -> ""
    }
}
