package com.dsh.photobak.ui.profile

import android.Manifest
import android.app.Activity
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.dsh.photobak.appContainer
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.domain.model.SourceKind
import com.dsh.photobak.ui.AlbumPickerActivity
import com.dsh.photobak.ui.RemoteDirPickerActivity
import com.dsh.photobak.util.TreeUris
import com.dsh.photobak.util.WifiSsid

/**
 * 新建/编辑任务页的源选择与 Wi-Fi 绑定：从 ProfileActivity 抽出的协作类。
 *
 * 四个 Activity Result launcher 必须在 Activity STARTED 之前注册——本类在
 * Activity 字段初始化 / onCreate 早期构造，满足该时机。
 * 源有两条路径，都不允许手填：
 * - 相册：跳到 [AlbumPickerActivity] 从系统媒体库里点选，免去逐级进目录；
 * - 目录：调用系统目录选择器（SAF）并持久化授权，覆盖没有被登记成相册的目录。
 */
class ProfilePickers(
    private val activity: ComponentActivity,
    private val vm: ProfileViewModel,
    private val configStore: ConfigStore,
    private val host: ProfileHost,
) {

    private val logs get() = activity.appContainer.logs

    private val locationPermissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.any { it }) {
            bindCurrentWifi()
        } else {
            host.toast("未授予定位权限，无法读取当前 Wi-Fi 名称")
        }
        host.refreshWifiViewsPost()
    }

    private val launcherSource =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@registerForActivityResult
            if (!TreeUris.persistRead(activity, uri)) {
                logs.log("警告：未能持久化目录授权，重启后可能需要重新选择")
            }
            vm.sourceKind = SourceKind.FOLDER
            vm.sourceTreeUri = uri.toString()
            vm.sourceLabel = TreeUris.label(uri)
            // 切到目录源时清空相册字段，避免保存出"两边都有值"的混合配置
            vm.albumId = 0L
            vm.albumName = ""
            host.refreshSourceViews()
            logs.log("已选择源目录：${vm.sourceLabel}")
        }

    private val launcherAlbum =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val id = data.getLongExtra(AlbumPickerActivity.EXTRA_ALBUM_ID, 0L)
            // 0 = 未选择。注意不能写 `<= 0`：bucketId 是路径哈希，负数完全合法。
            if (id == 0L) return@registerForActivityResult

            vm.sourceKind = SourceKind.ALBUM
            vm.albumId = id
            vm.albumName = data.getStringExtra(AlbumPickerActivity.EXTRA_ALBUM_NAME).orEmpty()
            vm.sourceTreeUri = ""
            vm.sourceLabel = ""
            host.refreshSourceViews()
            logs.log("已选择相册：${vm.albumName}")
        }

    private val launcherRemote =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            vm.remoteDir = data.getStringExtra(RemoteDirPickerActivity.EXTRA_PATH).orEmpty()
            val share = data.getStringExtra(RemoteDirPickerActivity.EXTRA_SHARE).orEmpty()

            if (share.isNotBlank()) {
                val connection = configStore.loadConnection()
                if (share != connection.share) {
                    configStore.saveConnection(connection.copy(share = share))
                    logs.log("共享名已更新为 $share")
                }
            }
            host.refreshRemoteViews()
        }

    fun pickSource() {
        launcherSource.launch(null)
    }

    fun pickAlbum(includeVideos: Boolean) {
        launcherAlbum.launch(AlbumPickerActivity.intent(activity, includeVideos))
    }

    fun pickRemote(currentRemoteDir: String) {
        val connection = configStore.loadConnection()
        if (!connection.isValid) {
            host.toast("请先在首页填写并保存 SMB 连接信息")
            return
        }
        launcherRemote.launch(RemoteDirPickerActivity.intent(activity, connection, currentRemoteDir))
    }

    fun requestBindWifi() {
        if (WifiSsid.hasPermission(activity)) {
            bindCurrentWifi()
        } else {
            val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    "android.permission.NEARBY_WIFI_DEVICES",
                )
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            locationPermissionLauncher.launch(permissions)
        }
    }

    private fun bindCurrentWifi() {
        val ssid = WifiSsid.current(activity)
        if (ssid == null) {
            host.toast("无法读取当前 Wi-Fi 名称：请确认已连接 Wi-Fi、开启系统定位并授予定位权限")
            return
        }
        vm.wifiSsid = ssid
        host.refreshWifiViews()
        logs.log("已绑定当前 Wi-Fi：$ssid")
        host.toast("已绑定：$ssid（保存任务后生效）")
    }
}
