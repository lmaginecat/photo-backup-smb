package com.dsh.photobak.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * 读取当前连接的 Wi-Fi 名称（SSID），供「任务绑定家庭 Wi-Fi」使用。
 *
 * Android 10+ 读取 SSID 需要定位权限（系统把 Wi-Fi 名称视为位置信息），
 * Android 13+ 还可使用附近的 Wi-Fi 设备权限；无权限/定位关闭/未连 Wi-Fi 时
 * 系统返回 `<unknown ssid>`，这里统一归一化为 null，由调用方给出可操作提示。
 * 本应用仅用该名称判断"是否在家里的网络"，不获取或上传位置。
 */
object WifiSsid {

    fun current(context: Context): String? {
        if (!hasPermission(context)) return null
        val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return null
        val raw = runCatching { manager.connectionInfo?.ssid }.getOrNull()
        return normalize(raw)
    }

    fun normalize(raw: String?): String? {
        val value = raw?.trim()?.trim('"')?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.equals("<unknown ssid>", ignoreCase = true)) return null
        if (value == "0x" || value.equals("null", ignoreCase = true)) return null
        return value
    }

    fun hasPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (fine) return true
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context, "android.permission.NEARBY_WIFI_DEVICES"
            ) == PackageManager.PERMISSION_GRANTED
    }
}
