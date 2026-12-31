package com.dsh.photobak.ui.main

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.dsh.photobak.appContainer
import com.dsh.photobak.util.PermissionReport

/**
 * 首页「后台权限体检」：从 MainActivity 抽出的权限块。
 *
 * 三个权限申请 launcher 必须在 Activity STARTED 之前注册——本类在 Activity 字段
 * 初始化 / onCreate 早期构造，满足该时机。权限状态的判定与申请入口都在这里，
 * 状态卡的渲染（tvPerm* 行）留在 Activity。
 */
class MainPermissions(
    private val activity: ComponentActivity,
    private val host: MainHost,
    private val onChanged: () -> Unit,
) {

    private val logs get() = activity.appContainer.logs

    private val notificationPermissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) logs.log("未授予通知权限，前台服务通知可能不显示")
        onChanged()
    }

    private val mediaPermissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val denied = result.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            logs.log("相册权限未全部授予：${denied.joinToString()}")
        }
        onChanged()
    }

    private val locationPermissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.none { it }) {
            logs.log("未授予定位权限：任务绑定 Wi-Fi 后无法读取当前 Wi-Fi 名称")
        }
        onChanged()
    }

    fun locationPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                "android.permission.NEARBY_WIFI_DEVICES",
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun locationGranted(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            activity, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (fine) return true
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(activity, "android.permission.NEARBY_WIFI_DEVICES") ==
            PackageManager.PERMISSION_GRANTED
    }

    fun mediaGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_MEDIA_VIDEO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    fun notificationsGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun batteryUnrestricted(): Boolean {
        val powerManager =
            activity.getSystemService(android.content.Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return powerManager.isIgnoringBatteryOptimizations(activity.packageName)
    }

    /** 后台权限体检卡：每次回到首页刷新，用户从系统设置返回后立即看到最新状态。 */
    fun report(): List<PermissionReport.Item> = PermissionReport.of(
        mediaGranted(), notificationsGranted(), batteryUnrestricted(), locationGranted()
    )

    /**
     * 开启后台自动备份时主动体检一次，避免「开了但系统不让跑」的静默失败。
     * 返回弹窗正文；返回 null 表示没有待办、不用打扰。
     */
    fun pendingPrompt(): String? {
        val items = report()
        if (PermissionReport.pending(items).isEmpty()) return null
        return PermissionReport.summary(items) +
            "\n\n未设置的项目可能让自动备份不触发、通知不显示或被系统杀后台。" +
            "可在下方「后台权限体检」逐项点开设置。"
    }

    /** 四个权限行的点击入口（相册 / 通知 / 电池 / 定位）。 */
    fun bindClicks(
        rowMedia: android.view.View,
        rowNotif: android.view.View,
        rowBattery: android.view.View,
        rowLocation: android.view.View,
    ) {
        rowMedia.setOnClickListener {
            if (mediaGranted()) {
                host.toast("相册权限已授权")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                mediaPermissionLauncher.launch(
                    arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
                )
            } else {
                mediaPermissionLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
            }
        }

        rowNotif.setOnClickListener {
            if (!notificationsGranted() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openNotificationSettings()
            }
        }

        rowBattery.setOnClickListener { requestIgnoreBatteryOptimization() }

        rowLocation.setOnClickListener {
            if (locationGranted()) {
                host.toast("定位权限已授权（仅用于识别当前 Wi-Fi 名称）")
            } else {
                locationPermissionLauncher.launch(locationPermissions())
            }
        }
    }

    fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            activity, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        if (batteryUnrestricted()) {
            host.toast("已在电池优化白名单中")
            return
        }
        runCatching {
            activity.startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${activity.packageName}")
                )
            )
        }.onFailure {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            host.toast("请在系统设置中允许应用后台运行")
        }
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        runCatching { activity.startActivity(intent) }.onFailure {
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${activity.packageName}")
                    )
                )
            }
            host.toast("请到系统设置中开启通知")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
