package com.dsh.photobak.backup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.appContainer
import com.dsh.photobak.scheduler

/**
 * 开机 / 应用升级后拉起前台服务。
 * 注意：部分 ROM 会拦截后台启动前台服务，这里只做 best-effort。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val store = ConfigStore(context)
        if (!store.autoStart || !store.serviceEnabled) return

        // 走门禁：连不到备份服务器时不拉起，避免开机后在后台空耗。
        runCatching { context.scheduler.onNetworkChanged(context, "开机") }
            .onFailure { context.appContainer.logs.log("开机拉起服务失败：${it.message}") }
    }
}
