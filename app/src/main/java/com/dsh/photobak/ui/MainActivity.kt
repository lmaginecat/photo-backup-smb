package com.dsh.photobak.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dsh.photobak.App
import com.dsh.photobak.appContainer
import com.dsh.photobak.LanScanner
import com.dsh.photobak.backup.BackupService
import com.dsh.photobak.backup.NetworkGate
import com.dsh.photobak.backup.ScheduleWorker
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.CorruptDataException
import com.dsh.photobak.data.DedupPendingStore
import com.dsh.photobak.data.HistoryStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.databinding.ActivityMainBinding
import com.dsh.photobak.databinding.ItemProfileBinding
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.smb.SmbClient
import com.google.android.material.color.MaterialColors
import com.dsh.photobak.util.BackupState
import com.dsh.photobak.util.Formats
import com.dsh.photobak.util.LogDiff
import com.dsh.photobak.util.PermissionReport
import com.dsh.photobak.domain.run.RunGateDecision
import com.dsh.photobak.util.RunSelection
import com.dsh.photobak.util.SmbErrors
import com.dsh.photobak.util.text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs
        get() = appContainer.logs


    /** 容器持有的运行协调器（实时状态 / 排队集合），替代 v1 的全局 RunStatus。 */
    private val runCtl: RunCoordinator
        get() = appContainer.run

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: ConfigStore
    private lateinit var profileStore: ProfileStore

    /**
     * 任务卡片绑定表：备份进行中要按 150ms 刷新进度，不能每次都整页重建
     * （重建会重挂监听、打断滚动，还会把用户正在操作的开关闪一下）。
     */
    private val runningItems = LinkedHashMap<String, ItemProfileBinding>()

    /** 已经处理过「打开 App 自动执行」的前台会话号；-1 保证首次进入也会执行。 */
    private var handledSession = -1

    /** 已经渲染进 tvLog 的行，以及它们的拼接结果——用于「只追加新增行」。 */
    private val shownLogLines = ArrayList<String>()
    private val shownLogText = StringBuilder()

    /** 当前被高亮成"执行中"的卡片；-null 表示没有。只在变化时改描边，避免每 150ms 重绘。 */
    private var highlightedRunningId: String? = null

    /** 数据文件损坏的提示只弹一次，避免每次重建/回到首页都重复弹出。 */
    private var corruptNotified = false

    /** 去重安全确认弹窗是否正在显示，避免 onResume 重入叠出多个对话框。 */
    private var dedupDialogShowing = false

    /** 局域网扫描进行中标记，防连点重复扫描。 */
    private var scanningLan = false

    /**
     * 日志是否跟随到底部。
     *
     * 不能在每次追加时现算 `canScrollVertically(1)`：采样可能落在用户滑动的中间帧，
     * 那一刻还在底部，于是把用户刚翻上去的位置又拽回底部。改成用触摸/滚动事件维护。
     */
    private var followLogTail = true

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) logs.log("未授予通知权限，前台服务通知可能不显示")
        refreshPermissions()
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val denied = result.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            logs.log("相册权限未全部授予：${denied.joinToString()}")
        }
        refreshPermissions()
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.none { it }) {
            logs.log("未授予定位权限：任务绑定 Wi-Fi 后无法读取当前 Wi-Fi 名称")
        }
        refreshPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        store = ConfigStore(this)
        profileStore = ProfileStore(this)

        fillConnection(store.loadConnection())
        bindActions()
        refreshPermissions()
        bindLogScroll()
        logs.log("界面已启动 · v${versionName()} · Android ${Build.VERSION.RELEASE}")
        collectLogs()
        collectBackupEvents()
        collectRunState()
        collectQueued()
        showLastCrash()
        requestNotificationPermission()
    }

    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    /**
     * 去重安全闸的首页确认：被拦下的批量清理计划会在首页弹出说明，用户确认后才真正执行。
     * 运行中不打扰；等本轮结束事件触发时再检查。
     */
    private fun checkPendingDedup() {
        if (dedupDialogShowing || runCtl.live.value != null) return
        val profiles = try {
            profileStore.list()
        } catch (e: CorruptDataException) {
            return
        }
        val store = DedupPendingStore(this, logs::log)
        val pending = store.loadValid(profiles) ?: return
        val profile = profiles.firstOrNull { it.id == pending.profileId } ?: return

        dedupDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle("去重安全确认")
            .setMessage(store.describe(pending, profile.dedupRecycle))
            .setCancelable(false)
            .setPositiveButton("确认清理 ${pending.deleteCount} 项") { _, _ ->
                dedupDialogShowing = false
                store.approve(pending.profileId, pending.deleteCount)
                logs.log("用户已确认去重清理 ${pending.deleteCount} 项（${pending.profileName}），开始执行")
                runGuarded(RunGateDecision.Entry.SINGLE) {
                    BackupService.startProfile(this, pending.profileId)
                    toast("已确认，开始清理重复副本")
                }
            }
            .setNegativeButton("暂不清理") { _, _ ->
                dedupDialogShowing = false
                store.clearPending()
                logs.log("用户选择暂不清理重复副本（${pending.profileName}），本轮不删除任何文件")
                toast("已暂不清理；下次执行时重新评估")
            }
            .setOnDismissListener { dedupDialogShowing = false }
            .show()
    }

    /**
     * 上一次进程崩溃时 App 会把堆栈写入 crash.log。这里读出来打到日志区，
     * 方便直接截图定位，而不是只能靠 adb logcat。
     */
    private fun showLastCrash() {
        val file = File(filesDir, App.CRASH_FILE)
        if (!file.exists()) return

        val text = runCatching { file.readText() }.getOrNull().orEmpty()
        if (text.isBlank()) {
            runCatching { file.delete() }
            return
        }

        logs.log("==== 检测到上次崩溃记录，以下为最后 60 行 ====")
        text.lines().filter { it.isNotBlank() }.takeLast(60).forEach { logs.log(it) }
        logs.log("==== 崩溃记录结束 ====")
        toast("已载入上次崩溃日志，见下方")

        // 只展示一次，避免每次启动都刷屏；原文件改名留档
        runCatching { file.renameTo(File(filesDir, "crash-last.log")) }
    }

    override fun onResume() {
        super.onResume()
        renderProfiles()
        refreshStatus()
        refreshPermissions()
        checkPendingDedup()
        if (store.serviceEnabled) {
            // 直接走门禁：可达才拉起，不可达就保持休眠。
            // 不能无条件 start() 再被引擎门禁停掉——那种"启动即停"会撞上系统
            // FGS 启动超时窗口，是 ForegroundServiceDidNotStartInTimeException 的根源。
            runCatching { NetworkGate.onNetworkChanged(this, "界面恢复", triggerBackup = false) }
        }
    }

    override fun onStart() {
        super.onStart()
        runAutoOnOpenIfNeeded()
    }

    /**
     * 「打开 App 时自动执行」。
     *
     * 按**前台会话**触发：每次从后台回到前台跑一次，同一次会话内（旋转、从编辑页返回、
     * 开关屏）不重复跑。早期用 Activity 内的布尔量一次性置位，导致"进程里 resume 过
     * 一次"之后新开启的任务永远不会自动执行——开关看着是开的，实际没有任何反应。
     *
     * 一批任务合并成一次请求发给服务：逐个 startProfile 会在服务已经开跑时被丢弃。
     */
    private fun runAutoOnOpenIfNeeded() {
        val session = (application as App).foregroundSession
        if (session == handledSession) return
        handledSession = session

        val profiles = try {
            profileStore.list().filter { it.isValid && (it.autoOnOpen || it.autoEnabled) }
        } catch (e: CorruptDataException) {
            reportCorrupt("任务配置", e)
            return
        }
        if (profiles.isEmpty()) return

        runGuarded(RunGateDecision.Entry.APP_OPEN) {
            BackupService.startBatch(this, profiles.map { it.id }, BackupService.TRIGGER_ON_APP_OPEN)
            logs.log(
                "打开 App 自动执行 ${profiles.size} 个任务：" +
                    profiles.joinToString("、") { it.name }
            )
        }
    }

    private fun fillConnection(connection: SmbConnection) {
        binding.etHost.setText(connection.host)
        binding.etShare.setText(connection.share)
        binding.etUser.setText(connection.user)
        binding.etPassword.setText(connection.password)
        binding.swService.isChecked = store.serviceEnabled
        binding.swAutoStart.isChecked = store.autoStart
        if (store.passwordLost) {
            // 密钥丢失/密文损坏：明确提示用户重填，不要让人以为"密码自己没了"
            logs.log("已保存的 SMB 密码无法解密（密钥可能已丢失），请重新输入密码并保存")
            toast("已保存的密码无法解密，请重新输入并保存")
        }
    }

    private fun readConnection(): SmbConnection = SmbConnection(
        host = binding.etHost.text?.toString()?.trim().orEmpty(),
        share = binding.etShare.text?.toString()?.trim().orEmpty(),
        user = binding.etUser.text?.toString()?.trim().orEmpty(),
        password = binding.etPassword.text?.toString().orEmpty(),
        domain = store.loadConnection().domain,
    )

    private fun bindActions() {
        binding.btnSaveConn.setOnClickListener {
            val connection = readConnection()
            if (!connection.isValid) {
                toast("服务器、共享名、用户名不能为空")
                return@setOnClickListener
            }
            store.saveConnection(connection)
            toast("连接信息已保存")
            logs.log("连接信息已保存：${connection.host}/${connection.share}")
            renderProfiles()
        }

        binding.btnTest.setOnClickListener {
            val connection = readConnection()
            if (!connection.isValid) {
                toast("服务器、共享名、用户名不能为空")
                return@setOnClickListener
            }
            runSmbTask("测试连接") {
                val client = SmbClient(connection, logs::log)
                val shares = client.listShares()
                val share = client.resolveShare()
                "连接成功\n共享列表：${shares.joinToString(", ")}\n当前使用：$share"
            }
        }

        binding.btnDetect.setOnClickListener {
            val connection = readConnection()
            if (!connection.isValid) {
                toast("服务器、共享名、用户名不能为空")
                return@setOnClickListener
            }
            lifecycleScope.launch {
                binding.btnDetect.isEnabled = false
                val shares = withContext(Dispatchers.IO) {
                    runCatching { SmbClient(connection, logs::log).listShares() }
                        .getOrElse {
                            logs.log("检测共享失败：${SmbErrors.describe(it).text}")
                            emptyList()
                        }
                }
                binding.btnDetect.isEnabled = true

                if (shares.isEmpty()) {
                    showDialog("检测共享", "没有获取到共享列表，请检查地址、账号、密码。")
                } else {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("选择共享")
                        .setItems(shares.toTypedArray()) { _, which ->
                            binding.etShare.setText(shares[which])
                            store.saveConnection(readConnection())
                            toast("已选择 ${shares[which]}，已保存")
                            renderProfiles()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        }

        binding.btnNewProfile.setOnClickListener {
            startActivity(ProfileActivity.newIntent(this, null))
        }

        binding.btnRunAll.setOnClickListener { runAllEnabledNow() }

        binding.btnHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }

        // 顶部进度条右侧的「暂停 / 继续」：与任务卡按钮、通知栏 action 共用同一个入口。
        binding.btnTopPause.setOnClickListener {
            val live = runCtl.live.value ?: return@setOnClickListener
            if (live.paused) {
                BackupService.requestResume(this)
            } else {
                BackupService.requestPause(this)
            }
        }

        binding.btnTopStop.setOnClickListener {
            if (runCtl.live.value == null) return@setOnClickListener
            BackupService.requestStop(this)
            logs.log("已请求停止当前备份（已上传的保留，未传的留待下次）")
        }

        binding.swService.setOnCheckedChangeListener { _, checked ->
            store.serviceEnabled = checked
            if (checked) {
                // 走门禁：可达才拉起，不可达就保持休眠，避免"启动即停"。
                // 连上后由 NetworkGate 自动恢复。这里只给中性提示，不承诺"已常驻"。
                NetworkGate.onNetworkChanged(this, "开启后台服务", triggerBackup = false)
                toast("已开启：连到备份服务器后自动备份，断开后自动休眠")
            } else {
                BackupService.stop(this)
                toast("后台自动备份已关闭")
            }
            // 定时窗口调度随后台开关启停
            runCatching { ScheduleWorker.ensureScheduled(this) }
            if (checked) promptPermissionsIfNeeded()
        }

        binding.swAutoStart.setOnCheckedChangeListener { _, checked ->
            store.autoStart = checked
        }

        binding.rowPermMedia.setOnClickListener {
            if (mediaGranted()) {
                toast("相册权限已授权")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                mediaPermissionLauncher.launch(
                    arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
                )
            } else {
                mediaPermissionLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
            }
        }

        binding.rowPermNotif.setOnClickListener {
            if (!notificationsGranted() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openNotificationSettings()
            }
        }

        binding.rowPermBattery.setOnClickListener { requestIgnoreBatteryOptimization() }

        binding.rowPermLocation.setOnClickListener {
            if (locationGranted()) {
                toast("定位权限已授权（仅用于识别当前 Wi-Fi 名称）")
            } else {
                locationPermissionLauncher.launch(locationPermissions())
            }
        }

        binding.btnScanLan.setOnClickListener { scanLan() }
    }

    private fun locationPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                "android.permission.NEARBY_WIFI_DEVICES",
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun locationGranted(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (fine) return true
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, "android.permission.NEARBY_WIFI_DEVICES") ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun mediaGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun notificationsGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun batteryUnrestricted(): Boolean {
        val powerManager = getSystemService(POWER_SERVICE) as? PowerManager ?: return false
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }

    /** 后台权限体检卡：每次回到首页刷新，用户从系统设置返回后立即看到最新状态。 */
    private fun refreshPermissions() {
        val items = PermissionReport.of(
            mediaGranted(), notificationsGranted(), batteryUnrestricted(), locationGranted()
        )
        binding.tvPermSummary.text = PermissionReport.summary(items)
        items.firstOrNull { it.key == "media" }?.let { bindPermState(binding.tvPermMediaState, it) }
        items.firstOrNull { it.key == "notifications" }?.let { bindPermState(binding.tvPermNotifState, it) }
        items.firstOrNull { it.key == "battery" }?.let { bindPermState(binding.tvPermBatteryState, it) }
        items.firstOrNull { it.key == "location" }?.let { bindPermState(binding.tvPermLocationState, it) }
    }

    private fun bindPermState(view: android.widget.TextView, item: PermissionReport.Item) {
        view.text = item.state
        view.setTextColor(if (item.ok) 0xFF1F6F5C.toInt() else 0xFFC62828.toInt())
    }

    /** 开启后台自动备份时主动体检一次，避免「开了但系统不让跑」的静默失败。 */
    private fun promptPermissionsIfNeeded() {
        val items = PermissionReport.of(
            mediaGranted(), notificationsGranted(), batteryUnrestricted(), locationGranted()
        )
        if (PermissionReport.pending(items).isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("后台权限体检")
            .setMessage(
                PermissionReport.summary(items) +
                    "\n\n未设置的项目可能让自动备份不触发、通知不显示或被系统杀后台。" +
                    "可在下方「后台权限体检」逐项点开设置。"
            )
            .setPositiveButton("查看") { _, _ ->
                binding.svPage.post { binding.svPage.smoothScrollTo(0, binding.cardPerm.top) }
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun requestIgnoreBatteryOptimization() {
        if (batteryUnrestricted()) {
            toast("已在电池优化白名单中")
            return
        }
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            toast("请在系统设置中允许应用后台运行")
        }
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        runCatching { startActivity(intent) }.onFailure {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
            toast("请到系统设置中开启通知")
        }
    }

    /** 扫描局域网 SMB 服务器：mDNS + 同网段 445 端口探测，选中后填入服务器地址。 */
    private fun scanLan() {
        if (scanningLan) return
        scanningLan = true
        binding.btnScanLan.isEnabled = false
        binding.btnScanLan.text = "扫描中…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { LanScanner.scan(this@MainActivity) }
                    .onFailure { logs.log("局域网扫描失败：${SmbErrors.describe(it).text}") }
                    .getOrNull()
            }
            scanningLan = false
            binding.btnScanLan.isEnabled = true
            binding.btnScanLan.text = "扫描局域网"
            if (result == null) {
                showDialog("扫描局域网", "扫描失败，请稍后重试")
                return@launch
            }
            logs.log(
                "局域网扫描：本机 ${result.localIp ?: "未知"}，mDNS ${result.mdnsHosts.size} 个，445 端口 ${result.portHosts.size} 个"
            )
            if (result.hosts.isEmpty()) {
                showDialog(
                    "扫描局域网",
                    if (result.localIp == null) {
                        "未能获取本机局域网地址，请确认已连接 Wi-Fi 后重试。"
                    } else {
                        "未发现开放 445 端口的 SMB 设备。\n请确认手机与服务器在同一 Wi-Fi，且服务器已开机。"
                    }
                )
                return@launch
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("选择服务器（${result.hosts.size} 台）")
                .setItems(result.hosts.toTypedArray()) { _, which ->
                    val host = result.hosts[which]
                    binding.etHost.setText(host)
                    toast("已填入 $host，请点「检测共享名」")
                    logs.log("已选择局域网服务器：$host")
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun renderProfiles() {
        // 配置损坏时绝不能把"空列表"当成"没有任务"：明确报错，且不触发任何写回
        val profiles = try {
            profileStore.list()
        } catch (e: CorruptDataException) {
            reportCorrupt("任务配置", e)
            binding.llProfiles.removeAllViews()
            runningItems.clear()
            binding.tvProfileEmpty.visibility = View.VISIBLE
            binding.tvProfileEmpty.text = "任务配置读取失败：文件已损坏\n原文件与 .corrupt 副本已保留，未被覆盖"
            return
        }
        val connection = store.loadConnection()
        val history = try {
            HistoryStore(this).list()
        } catch (e: CorruptDataException) {
            reportCorrupt("备份记录", e)
            emptyList()
        }

        // 重建列表时内容高度会瞬间塌陷，NestedScrollView 会把 scrollY 夹到很小的值，
        // 表现为「备份跑完一次，页面自己跳回顶部」。记下位置，重建后还原。
        val pageOffset = binding.svPage.scrollY

        binding.llProfiles.removeAllViews()
        runningItems.clear()
        binding.tvProfileEmpty.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE

        profiles.forEach { profile ->
            val item = ItemProfileBinding.inflate(layoutInflater, binding.llProfiles, false)
            item.tvName.text = profile.name.ifBlank { "未命名任务" }
            item.tvSource.text = "源：${profile.displaySource}"
            item.tvTarget.text = "目标：${profile.targetText(connection)}"

            val last = history.firstOrNull { it.profileId == profile.id }
            val liveProfileId = runCtl.live.value?.profileId
        val stale = last != null && BackupState.isInterrupted(last, liveProfileId = liveProfileId)
            item.tvState.text = BackupState.label(last, liveProfileId = liveProfileId)
            item.tvState.setTextColor(
                if (stale) 0xFF757575.toInt() else stateColor(last?.status)
            )
            // 记下原始状态：运行结束后（live 变 null 但列表还没重建）要能还原回来，
            // 否则卡片会一直挂着"备份中"，和顶部状态卡自相矛盾。
            item.tvState.tag = last
            item.root.tag = profile
            item.tvBadge.visibility = CardLayout.INVISIBLE

            // 配置摘要与"上次执行结果"分开存：任务跑起来时要把后半段让位给实时进度，
            // 否则会出现"上次 刚刚：进行中"这种自相矛盾的句子。
            val metaBase = ProfileCardText.base(profile)
            item.tvMeta.tag = metaBase
            item.tvMeta.text = ProfileCardText.meta(
                profile = profile,
                last = last,
                running = runCtl.live.value?.profileId == profile.id,
            )

            item.swAuto.isChecked = profile.autoEnabled
            item.swAuto.setOnCheckedChangeListener { _, checked ->
                try {
                    profileStore.setAutoEnabled(profile.id, checked)
                } catch (t: Throwable) {
                    logs.log("自动备份开关保存失败：${t.javaClass.simpleName} ${t.message}")
                    toast("保存失败：任务配置无法写入，请检查存储空间")
                    // 以磁盘为准重建卡片，避免开关停在"看起来已生效"的状态
                    renderProfiles()
                    return@setOnCheckedChangeListener
                }
                logs.log("任务「${profile.name}」自动备份：${if (checked) "开启" else "关闭"}")
                runCatching { ScheduleWorker.ensureScheduled(this) }
                if (checked && !store.serviceEnabled) {
                    toast("已加入自动备份，别忘了打开「启用后台自动备份」")
                }
            }

            item.btnRun.setOnClickListener {
                val live = runCtl.live.value
                if (live?.profileId == profile.id) {
                    // 执行中的卡片按钮变成「暂停 / 继续」，不再只是不可点的状态文字
                    if (live.paused) {
                        BackupService.requestResume(this)
                    } else {
                        BackupService.requestPause(this)
                    }
                } else {
                    runProfileNow(profile.id)
                }
            }

            item.btnMore.setOnClickListener { openProfileMenu(profile) }

            binding.llProfiles.addView(item.root)
            runningItems[profile.id] = item
        }

        // 重建后立刻套用当前运行态：备份跑着的时候从编辑页返回，进度条不能丢
        highlightedRunningId = null
        applyLive(runCtl.live.value)

        if (pageOffset > 0) {
            binding.svPage.post { binding.svPage.scrollTo(0, pageOffset) }
        }
    }

    /**
     * 订阅运行中的实时进度。
     *
     * 以前界面只在 `appContainer.finished.finishedAt`（结束）时刷新一次，所以一个几百 MB
     * 的视频传了两分钟，卡片仍然写着「空闲」——用户以为任务没跑。
     * 现在状态由 [RunCoordinator] 以 150ms 节流推送，卡片和顶部状态卡跟着走。
     */
    private fun collectRunState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                runCtl.live.collect { live -> applyLive(live) }
            }
        }
    }

    /** 排队状态单独订阅：执行中再点别的任务不会丢，但必须让用户看见"已排队"。 */
    private fun collectQueued() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                runCtl.queued.collect { applyLive(runCtl.live.value) }
            }
        }
    }

    /**
     * 三种状态的视觉区分：
     * - **执行中**：徽标「执行中」+ 主色描边 + 进度条，按钮锁成"上传中 xx%"；
     * - **排队中**：徽标「排队中」+ 橙色状态，按钮"排队中…"，但卡片仍可点开编辑；
     * - **其它**：完全可操作，立即执行/编辑/查看记录都不受执行中的任务影响。
     *
     * 后两条就是"执行任务不再独占界面"的落点——除了正在跑的那一份，其它卡片
     * 一律保持可交互，不需要等它结束。
     */
    private fun applyLive(live: RunState?) {
        val queued = runCtl.queued.value

        if (live == null) {
            highlight(null)
            runningItems.forEach { (id, item) ->
                val pending = id in queued
                val state = if (pending) CardLayout.State.QUEUED else CardLayout.State.DONE
                applyCardSlots(item, state)
                item.tvBadge.text = "排队中"
                item.tvBadge.setTextColor(QUEUED_COLOR)
                item.btnRun.isEnabled = !pending
                item.btnRun.text = if (pending) "排队中…" else "立即执行"
                if (pending) {
                    item.tvState.text = "排队中"
                    item.tvState.setTextColor(QUEUED_COLOR)
                } else {
                    restoreIdle(item)
                }
            }
            refreshStatus()
            return
        }

        binding.tvStatusTitle.text =
            if (live.paused) "已暂停：${live.profileName}" else "正在备份：${live.profileName}"
        binding.tvStatusDetail.text = live.text()
        bindTopRunControls(live)

        runningItems.forEach { (id, item) ->
            val active = id == live.profileId
            val pending = !active && id in queued
            val state = when {
                active -> CardLayout.State.RUNNING
                pending -> CardLayout.State.QUEUED
                else -> CardLayout.State.IDLE
            }
            applyCardSlots(item, state)

            when {
                active -> {
                    val paused = live.paused
                    val accent = if (paused) PAUSED_COLOR else RUNNING_COLOR
                    (item.tvMeta.tag as? String)?.let { item.tvMeta.text = it }
                    item.tvState.text = if (paused) "已暂停" else "备份中"
                    item.tvState.setTextColor(accent)
                    item.tvBadge.text = if (paused) "已暂停" else "执行中"
                    item.tvBadge.setTextColor(accent)
                    item.tvRun.text = live.text()
                    // 暂停时冻结不确定进度动画，避免“已暂停”还在呼吸
                    item.pbRun.isIndeterminate = !live.hasPercent && !paused
                    // 关闭进度动画：150ms 一次 setProgressCompat(..., true) 会持续插值重绘，
                    // 视觉上像在呼吸；固定高度 + 无动画后卡片完全不跳。
                    if (live.hasPercent) item.pbRun.setProgressCompat(live.percent, false)
                    item.btnRun.isEnabled = true
                    item.btnRun.text = if (paused) "继续" else "暂停"
                }

                pending -> {
                    (item.tvMeta.tag as? String)?.let { item.tvMeta.text = it }
                    item.tvState.text = "排队中"
                    item.tvState.setTextColor(QUEUED_COLOR)
                    item.tvBadge.text = "排队中"
                    item.tvBadge.setTextColor(QUEUED_COLOR)
                    item.btnRun.isEnabled = false
                    item.btnRun.text = "排队中…"
                }

                else -> {
                    item.btnRun.isEnabled = true
                    item.btnRun.text = "立即执行"
                    restoreIdle(item)
                }
            }
        }
        highlight(live.profileId)
    }

    /**
     * 按 [CardLayout] 契约设置 3 个条件槽位的显隐。
     * 只用 VISIBLE / INVISIBLE，绝不用 GONE —— GONE 会让卡片在状态切换时少一截。
     */
    private fun applyCardSlots(item: ItemProfileBinding, state: CardLayout.State) {
        val slots = CardLayout.slots(state)
        item.tvBadge.visibility = slots.badge
        item.pbRun.visibility = slots.progress
        item.tvRun.visibility = slots.runText
    }

    /** 把一张非活跃卡片恢复成"上次执行结果"，运行结束时也要能立刻回到这个状态。 */
    private fun restoreIdle(item: ItemProfileBinding) {
        val last = item.tvState.tag as? BackupRecord
        val liveProfileId = runCtl.live.value?.profileId
        val stale = last != null && BackupState.isInterrupted(last, liveProfileId = liveProfileId)
        item.tvState.text = BackupState.label(last, liveProfileId = liveProfileId)
        item.tvState.setTextColor(if (stale) 0xFF757575.toInt() else stateColor(last?.status))
        val profile = item.root.tag as? BackupProfile ?: return
        item.tvMeta.text = ProfileCardText.meta(profile, last, running = false)
    }

    /** 只给正在执行的那张卡片加描边，且只在"谁是执行中"变化时改，避免高频重绘。 */
    private fun highlight(id: String?) {
        if (highlightedRunningId == id) return
        highlightedRunningId = id
        runningItems.forEach { (pid, item) ->
            val on = pid == id
            // 描边粗细恒定 1dp（与 XML 一致），只切颜色：1dp<->2dp 来回设会触发整卡重绘，
            // 观感上像边框在跳；主色 vs outline 的区分仍然保留。
            item.root.strokeWidth = dp(1)
            item.root.strokeColor = if (on) {
                MaterialColors.getColor(item.root, com.google.android.material.R.attr.colorPrimary)
            } else {
                MaterialColors.getColor(item.root, com.google.android.material.R.attr.colorOutline)
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun stateColor(status: BackupStatus?): Int = when (status) {
        null -> 0xFF757575.toInt()
        BackupStatus.RUNNING -> RUNNING_COLOR
        BackupStatus.FAILED -> 0xFFC62828.toInt()
        BackupStatus.PARTIAL -> 0xFFEF6C00.toInt()
        else -> 0xFF1F6F5C.toInt()
    }

    /** 卡片右上角「更多」：对齐 NasCabOS 的操作菜单。 */
    private fun openProfileMenu(profile: BackupProfile) {
        val actions = arrayOf(
            "上传新增文件（增量）",
            "上传全部文件（忽略索引）",
            "校验备份（检查远端完整性）",
            "编辑任务",
            "查看备份记录",
            "查看文件上传记录",
            "删除任务",
        )
        AlertDialog.Builder(this)
            .setTitle(profile.name.ifBlank { "未命名任务" })
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> runProfileNow(profile.id)
                    1 -> runProfileNow(profile.id, full = true)
                    2 -> startActivity(VerifyActivity.intent(this, profile.id))
                    3 -> startActivity(ProfileActivity.newIntent(this, profile.id))
                    4 -> startActivity(Intent(this, HistoryActivity::class.java))
                    5 -> startActivity(FileLogActivity.forProfile(this, profile.id))
                    6 -> confirmDelete(profile)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 所有执行入口的统一门禁：先探测服务器可达性，不可达就提示且不启动服务（不写历史）。
     *
     * 探测在 IO 线程做（445 端口、1.5 秒超时，带 30 秒 TTL 缓存），主线程只等结果。
     * 用户口径是"没连到服务器就完全不执行"，所以三个入口（打开 App / 立即执行 /
     * 一键执行）都必须过这一关，不再是"跑了然后全部跳过"。
     */
    private fun runGuarded(entry: RunGateDecision.Entry, action: () -> Unit) {
        lifecycleScope.launch {
            val reachable = withContext(Dispatchers.IO) {
                NetworkGate.isReachable(this@MainActivity)
            }
            val decision = RunGateDecision.decide(reachable, entry)
            if (!decision.allowed) {
                toast(decision.message)
                logs.log(decision.message)
                return@launch
            }
            action()
        }
    }

    /**
     * 首页「一键执行」：把当前所有有效且开启了自动备份的任务合并成一次请求。
     *
     * 和「打开 App 自动执行」一样走 [BackupService.startBatch]——逐份 startProfile
     * 会在服务已开跑时被丢弃，一键执行尤其容易踩到（任务多时几乎必现）。
     * 手动点击属于显式请求，不受网络门禁拦截：连不上服务器也会留下失败记录，
     * 用户能立刻看到反馈，而不是点了没反应。
     */
    private fun runAllEnabledNow() {
        val connection = readConnection()
        if (!connection.isValid) {
            toast("请先填写并保存 SMB 连接信息")
            return
        }
        store.saveConnection(connection)

        val targets = try {
            RunSelection.enabled(profileStore.list())
        } catch (e: CorruptDataException) {
            reportCorrupt("任务配置", e)
            return
        }
        if (targets.isEmpty()) {
            toast("没有已开启自动备份的有效任务，请先在任务卡片上打开开关")
            return
        }

        val busy = runCtl.live.value != null
        runGuarded(RunGateDecision.Entry.BATCH) {
            BackupService.startBatch(this, targets.map { it.id }, BackupService.TRIGGER_RUN_ALL)
            val message = if (busy) {
                "「${targets.size} 个任务」已加入队列，当前任务结束后开始（不影响正在执行的任务）"
            } else {
                "已开始执行 ${targets.size} 个任务，进度见通知与日志"
            }
            toast(message)
            logs.log(message)
        }
    }

    private fun runProfileNow(profileId: String, full: Boolean = false) {
        val connection = readConnection()
        if (!connection.isValid) {
            toast("请先填写并保存 SMB 连接信息")
            return
        }
        store.saveConnection(connection)

        val profile = try {
            profileStore.find(profileId)
        } catch (e: CorruptDataException) {
            reportCorrupt("任务配置", e)
            return
        }
        if (profile == null || !profile.isValid) {
            toast("任务缺少备份源，请先编辑任务选择相册或目录")
            return
        }

        val running = runCtl.live.value
        if (running?.profileId == profileId) {
            toast(
                if (running.paused) {
                    "「${profile.name}」已暂停，请先点击任务卡上的「继续」恢复执行"
                } else {
                    "「${profile.name}」正在执行中，无需重复启动"
                }
            )
            return
        }
        val busy = running != null

        if (full) {
            AlertDialog.Builder(this)
                .setTitle("上传全部文件")
                .setMessage(
                    "将忽略增量索引，把相册/目录里的每个文件都按「${profile.conflict.label}」策略重新处理一遍。\n\n" +
                        "已经上传过的文件如果选择「覆盖」，会被重新上传。" +
                        if (busy) "\n\n当前有任务正在执行，本次请求会排在其后开始。" else ""
                )
                .setPositiveButton("开始") { _, _ ->
                    runGuarded(RunGateDecision.Entry.SINGLE) {
                        BackupService.startProfile(this, profileId, full = true)
                        toast(queueText(profile.name, busy))
                        logs.log(queueText(profile.name, busy))
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        runGuarded(RunGateDecision.Entry.SINGLE) {
            BackupService.startProfile(this, profileId)
            toast(queueText(profile.name, busy))
            logs.log(queueText(profile.name, busy))
        }
    }

    /**
     * 执行中再点别的任务不是"被拒绝"，而是排队——把这件事说清楚，
     * 否则用户点完看到卡片没变化，会以为按钮坏了。
     */
    private fun queueText(name: String, busy: Boolean): String =
        if (busy) "「$name」已加入队列，当前任务结束后开始（不影响正在执行的任务）"
        else "「$name」已开始，进度见通知与日志"

    private fun confirmDelete(profile: BackupProfile) {
        val running = runCtl.live.value?.profileId == profile.id
        AlertDialog.Builder(this)
            .setTitle("删除任务")
            .setMessage(
                if (running) {
                    "「${profile.name.ifBlank { "未命名任务" }}」正在执行中。删除后本次执行仍会继续到结束（不会被中断），" +
                        "历史记录里会保留这一次的结果。\n\n确定删除？"
                } else {
                    "确定删除「${profile.name.ifBlank { "未命名任务" }}」？已备份的文件不会被删除。"
                }
            )
            .setPositiveButton("删除") { _, _ ->
                try {
                    profileStore.delete(profile.id)
                } catch (t: Throwable) {
                    logs.log("删除任务失败：${t.javaClass.simpleName} ${t.message}")
                    toast("删除失败：任务配置无法写入，请检查存储空间")
                    return@setPositiveButton
                }
                logs.log(
                    if (running) "任务已删除（执行中的这一轮会继续跑完）：${profile.name}"
                    else "任务已删除：${profile.name}"
                )
                runCatching { ScheduleWorker.ensureScheduled(this) }
                renderProfiles()
                refreshStatus()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun runSmbTask(title: String, block: suspend () -> String) {
        lifecycleScope.launch {
            binding.btnTest.isEnabled = false
            val message = withContext(Dispatchers.IO) {
                runCatching { block() }.getOrElse { "操作失败：${SmbErrors.describe(it).withDetail}" }
            }
            binding.btnTest.isEnabled = true
            logs.log(message.replace("\n", " | "))
            showDialog(title, message)
        }
    }

    private fun collectLogs() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                logs.lines.collect { lines -> renderLogs(lines) }
            }
        }
    }

    /**
     * 日志增量渲染。
     *
     * 旧写法每来一行就 `tvLog.text = 全量` + `fullScroll(底)`。整体 setText 会把
     * 滚动位置打回顶部，紧接着又被迫拉到底——备份时一秒好几行日志，看上去就是
     * 日志框在反复上下滑动；用户想上滑看历史，也会被不停拽回底部。
     *
     * 现在：
     * - 只 append 新增的行（append 不会改变滚动位置）；
     * - 只有当用户本来就停在底部时才跟随到底，手动上滑期间完全不打扰；
     * - 渲染超过 [LOG_LINES_KEPT] 行才整体重设一次，并还原滚动位置。
     */
    private fun renderLogs(lines: List<String>) {
        if (lines.isEmpty()) {
            shownLogLines.clear()
            shownLogText.setLength(0)
            binding.tvLog.text = ""
            return
        }

        val stickToBottom = followLogTail
        val delta = LogDiff.delta(shownLogLines, lines)

        if (delta == null) {
            rebuildLogs(lines)
        } else {
            appendLogLines(delta)
        }

        if (shownLogLines.size > LOG_LINES_KEPT) {
            rebuildLogs(shownLogLines.takeLast(LOG_LINES_KEPT / 2))
        }

        if (stickToBottom) {
            // 只滚日志框自己。用 fullScroll 会顺带向外层 svPage 请求"把这块露出来"，
            // 备份时日志几百毫秒一条，整页就会被一行行地往下拽——用户正在看的任务卡片
            // 会自己滑走，看起来就像"执行中的任务在抢界面"。scrollTo 是纯局部的。
            binding.svLog.post {
                val content = binding.svLog.getChildAt(0)?.height ?: return@post
                binding.svLog.scrollTo(0, (content - binding.svLog.height).coerceAtLeast(0))
            }
        }
    }

    /**
     * 日志框的跟随策略：手指一碰就不再抢滚动位置，等他自己滚回底部再恢复跟随。
     * 单纯按「追加时是否在底部」判断会踩到滑动中间帧，把用户刚翻上去的位置又拽下来。
     */
    private fun bindLogScroll() {
        binding.svLog.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> followLogTail = false
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    followLogTail = !binding.svLog.canScrollVertically(1)
            }
            false
        }
        binding.svLog.setOnScrollChangeListener { _, _, _, _, _ ->
            if (!binding.svLog.canScrollVertically(1)) followLogTail = true
        }
    }

    private fun appendLogLines(fresh: List<String>) {
        if (fresh.isEmpty()) return
        val chunk = fresh.joinToString("\n", prefix = if (shownLogText.isEmpty()) "" else "\n")
        shownLogLines.addAll(fresh)
        shownLogText.append(chunk)
        binding.tvLog.append(chunk)
    }

    private fun rebuildLogs(lines: List<String>) {
        val offset = binding.svLog.scrollY
        shownLogLines.clear()
        shownLogLines.addAll(lines)
        shownLogText.setLength(0)
        shownLogText.append(lines.joinToString("\n"))
        binding.tvLog.text = shownLogText
        binding.svLog.post { binding.svLog.scrollTo(0, offset) }
    }

    private companion object {
        /** 渲染上限。LogBus 只留 500 行，这里留得更多，用户能往上翻更久。 */
        const val LOG_LINES_KEPT = 2000

        /** "进行中"的统一配色（蓝），与"成功"的绿、"异常"的红区分开。 */
        val RUNNING_COLOR = 0xFF1565C0.toInt()

        /** "排队中"用橙色：不是错误，也不等于正在跑，需要和两者都区分开。 */
        val QUEUED_COLOR = 0xFFEF6C00.toInt()

        /** "已暂停"沿用橙色警示态：进度停住但任务并未结束。 */
        val PAUSED_COLOR = 0xFFEF6C00.toInt()
    }

    /**
     * 顶部状态卡的运行控件：运行中显示进度条与「暂停 / 继续」按钮，空闲时隐藏但保留占位，
     * 避免卡片在开始/结束时高度跳动。标题与详情文案由调用方设置。
     */
    private fun bindTopRunControls(live: RunState?) {
        if (live == null) {
            binding.btnTopPause.visibility = View.INVISIBLE
            binding.btnTopStop.visibility = View.INVISIBLE
            binding.pbTopRun.visibility = View.INVISIBLE
            return
        }
        val paused = live.paused
        binding.btnTopPause.visibility = View.VISIBLE
        binding.btnTopPause.text = if (paused) "继续" else "暂停"
        binding.btnTopStop.visibility = View.VISIBLE
        binding.pbTopRun.visibility = View.VISIBLE
        // 暂停时冻结不确定进度动画，与任务卡保持一致
        binding.pbTopRun.isIndeterminate = !live.hasPercent && !paused
        if (live.hasPercent) binding.pbTopRun.setProgressCompat(live.percent, false)
    }

    /** 备份结束时刷新状态卡与任务卡片，避免界面停留在旧结果。 */
    private fun collectBackupEvents() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                appContainer.finished.finishedAt.drop(1).collect {
                    refreshStatus()
                    renderProfiles()
                    checkPendingDedup()
                }
            }
        }
    }

    private fun refreshStatus() {
        // 正在跑的时候顶部不显示"上次备份"，否则会把实时进度盖掉
        val live = runCtl.live.value
        if (live != null) {
            binding.tvStatusTitle.text =
                if (live.paused) "已暂停：${live.profileName}" else "正在备份：${live.profileName}"
            binding.tvStatusDetail.text = live.text()
            bindTopRunControls(live)
            return
        }
        bindTopRunControls(null)

        val latest = try {
            HistoryStore(this).latest()
        } catch (e: CorruptDataException) {
            reportCorrupt("备份记录", e)
            binding.tvStatusTitle.text = "备份记录损坏"
            binding.tvStatusDetail.text = "原文件与 .corrupt 副本已保留，未被覆盖为空数据"
            return
        }
        if (latest == null) {
            val profileCount = try {
                profileStore.list().size
            } catch (e: CorruptDataException) {
                reportCorrupt("任务配置", e)
                binding.tvStatusTitle.text = "任务配置损坏"
                binding.tvStatusDetail.text = "原文件与 .corrupt 副本已保留，未被覆盖为空数据"
                return
            }
            // 不能只看「没有记录」就说「先添加任务」——离线被门禁拦截时任务有配置但从没执行，
            // 同样没有记录。按任务数区分，避免误导。
            val (title, detail) = StatusCardText.noHistory(profileCount)
            binding.tvStatusTitle.text = title
            binding.tvStatusDetail.text = detail
            return
        }
        binding.tvStatusTitle.text = "上次备份 " + Formats.relative(latest.startedAt)
        binding.tvStatusDetail.text = buildString {
            append(latest.profileName)
            append(" · ")
            append(latest.status.label)
            if (latest.message.isNotBlank()) {
                append(" · ")
                append(latest.message)
            }
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun showDialog(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show()
    }

    /**
     * 数据文件损坏的统一提示：日志留细节，界面只弹一次（避免每次重建/返回首页都弹），
     * 并写明原文件与 .corrupt 副本都在——数据没有被清空，后续操作也不会把它覆盖成空。
     */
    private fun reportCorrupt(what: String, error: Throwable) {
        logs.log("${what}读取失败：${error.javaClass.simpleName} ${error.message}")
        if (!corruptNotified) {
            corruptNotified = true
            toast("${what}已损坏（原文件与 .corrupt 副本已保留）")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
