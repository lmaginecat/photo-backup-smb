package com.dsh.photobak.ui.main

import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.dsh.photobak.LanScanner
import com.dsh.photobak.appContainer
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.smb.SmbProber
import com.dsh.photobak.util.SmbErrors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 首页 SMB 连接表单的动作（保存 / 测试 / 检测共享 / 扫描局域网）：
 * 从 MainActivity 抽出的协作类。SMB 探测的实际执行下沉到 [SmbProber]，
 * ui 层不直接构造 SmbClient。
 */
class MainConnections(
    private val activity: ComponentActivity,
    private val store: ConfigStore,
    private val dialogs: MainDialogs,
    private val host: MainHost,
    private val readInput: () -> SmbConnection,
    private val applyShare: (String) -> Unit,
    private val applyHost: (String) -> Unit,
    private val onSaved: () -> Unit,
    private val btnTest: TextView,
    private val btnDetect: TextView,
    private val btnScanLan: TextView,
) {

    private val logs get() = activity.appContainer.logs
    private val prober = SmbProber { logs.log(it) }

    /** 局域网扫描进行中标记，防连点重复扫描。 */
    private var scanningLan = false

    fun save() {
        val connection = readInput()
        if (!connection.isValid) {
            host.toast("服务器、共享名、用户名不能为空")
            return
        }
        store.saveConnection(connection)
        host.toast("连接信息已保存")
        logs.log("连接信息已保存：${connection.host}/${connection.share}")
        onSaved()
    }

    fun test() {
        val connection = readInput()
        if (!connection.isValid) {
            host.toast("服务器、共享名、用户名不能为空")
            return
        }
        runSmbTask("测试连接") { prober.testConnection(connection) }
    }

    fun detectShares() {
        val connection = readInput()
        if (!connection.isValid) {
            host.toast("服务器、共享名、用户名不能为空")
            return
        }
        activity.lifecycleScope.launch {
            btnDetect.isEnabled = false
            val shares = withContext(Dispatchers.IO) {
                runCatching { prober.listShares(connection) }
                    .getOrElse {
                        logs.log("检测共享失败：${SmbErrors.describe(it).text}")
                        emptyList()
                    }
            }
            btnDetect.isEnabled = true

            if (shares.isEmpty()) {
                dialogs.showDialog("检测共享", "没有获取到共享列表，请检查地址、账号、密码。")
            } else {
                AlertDialog.Builder(activity)
                    .setTitle("选择共享")
                    .setItems(shares.toTypedArray()) { _, which ->
                        applyShare(shares[which])
                        store.saveConnection(readInput())
                        host.toast("已选择 ${shares[which]}，已保存")
                        onSaved()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    /** 扫描局域网 SMB 服务器：mDNS + 同网段 445 端口探测，选中后填入服务器地址。 */
    fun scanLan() {
        if (scanningLan) return
        scanningLan = true
        btnScanLan.isEnabled = false
        btnScanLan.text = "扫描中…"
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { LanScanner.scan(activity) }
                    .onFailure { logs.log("局域网扫描失败：${SmbErrors.describe(it).text}") }
                    .getOrNull()
            }
            scanningLan = false
            btnScanLan.isEnabled = true
            btnScanLan.text = "扫描局域网"
            if (result == null) {
                dialogs.showDialog("扫描局域网", "扫描失败，请稍后重试")
                return@launch
            }
            logs.log(
                "局域网扫描：本机 ${result.localIp ?: "未知"}，mDNS ${result.mdnsHosts.size} 个，445 端口 ${result.portHosts.size} 个"
            )
            if (result.hosts.isEmpty()) {
                dialogs.showDialog(
                    "扫描局域网",
                    if (result.localIp == null) {
                        "未能获取本机局域网地址，请确认已连接 Wi-Fi 后重试。"
                    } else {
                        "未发现开放 445 端口的 SMB 设备。\n请确认手机与服务器在同一 Wi-Fi，且服务器已开机。"
                    }
                )
                return@launch
            }
            AlertDialog.Builder(activity)
                .setTitle("选择服务器（${result.hosts.size} 台）")
                .setItems(result.hosts.toTypedArray()) { _, which ->
                    val server = result.hosts[which]
                    applyHost(server)
                    host.toast("已填入 $server，请点「检测共享名」")
                    logs.log("已选择局域网服务器：$server")
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun runSmbTask(title: String, block: suspend () -> String) {
        activity.lifecycleScope.launch {
            btnTest.isEnabled = false
            val message = withContext(Dispatchers.IO) {
                runCatching { block() }.getOrElse { "操作失败：${SmbErrors.describe(it).withDetail}" }
            }
            btnTest.isEnabled = true
            logs.log(message.replace("\n", " | "))
            dialogs.showDialog(title, message)
        }
    }
}
