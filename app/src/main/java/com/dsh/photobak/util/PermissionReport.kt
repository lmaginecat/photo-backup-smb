package com.dsh.photobak.util

/**
 * 后台权限体检的纯逻辑：把各项授权状态整理成可展示的行与总结。
 * 与 Android API 解耦，方便单测；实际状态由界面查询后传入。
 */
object PermissionReport {

    data class Item(
        val key: String,
        val label: String,
        val ok: Boolean,
        val state: String,
    )

    fun of(
        mediaGranted: Boolean,
        notificationsGranted: Boolean,
        batteryUnrestricted: Boolean,
        /** 任务绑定 Wi-Fi 名称需要定位权限（Android 10+ 读取 SSID 的系统要求）。 */
        locationGranted: Boolean,
    ): List<Item> = listOf(
        Item(
            key = "media",
            label = "相册读取权限",
            ok = mediaGranted,
            state = if (mediaGranted) "已授权" else "未授权 · 点此授权",
        ),
        Item(
            key = "notifications",
            label = "通知权限",
            ok = notificationsGranted,
            state = if (notificationsGranted) "已开启" else "未开启 · 点此开启",
        ),
        Item(
            key = "battery",
            label = "忽略电池优化",
            ok = batteryUnrestricted,
            state = if (batteryUnrestricted) "已放行" else "受限 · 点此设置",
        ),
        Item(
            key = "location",
            label = "定位权限（识别 Wi-Fi 名称）",
            ok = locationGranted,
            state = if (locationGranted) "已授权" else "未授权 · 点此授权",
        ),
    )

    fun pending(items: List<Item>): List<Item> = items.filterNot { it.ok }

    fun summary(items: List<Item>): String {
        val missing = pending(items)
        return if (missing.isEmpty()) {
            "全部已设置，后台自动备份不受系统限制"
        } else {
            "还有 ${missing.size} 项未设置：${missing.joinToString("、") { it.label }}"
        }
    }
}
