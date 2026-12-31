package com.dsh.photobak.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.ViewModelProvider
import com.dsh.photobak.scheduler
import com.dsh.photobak.appContainer
import com.dsh.photobak.backup.BackupService
import com.dsh.photobak.backup.ScheduleWorker
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.CorruptDataException
import com.dsh.photobak.data.HistoryStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.databinding.ActivityMainBinding
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.domain.run.RunGateDecision
import com.dsh.photobak.ui.main.CrashLog
import com.dsh.photobak.ui.main.LogView
import com.dsh.photobak.ui.main.MainColors
import com.dsh.photobak.ui.main.MainDialogs
import com.dsh.photobak.ui.main.MainConnections
import com.dsh.photobak.ui.main.MainHost
import com.dsh.photobak.ui.main.MainPermissions
import com.dsh.photobak.ui.main.MainRunEntries
import com.dsh.photobak.ui.main.MainViewModel
import com.dsh.photobak.ui.main.ProfileCards
import com.dsh.photobak.ui.main.StatusCards
import com.dsh.photobak.util.PermissionReport
import com.dsh.photobak.ui.StatusCardText
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * 首页：连接表单 / 任务卡片 / 日志区 / 权限体检 / 执行入口的编排层。
 *
 * v4-d 起职责拆分：跨旋转状态与文案决策在 [MainViewModel]；权限块在
 * [MainPermissions]；卡片渲染在 [ProfileCards]；顶部状态卡在 [StatusCards]；
 * 日志区在 [LogView]；对话框在 [MainDialogs]；连接表单动作在 [MainConnections]；
 * 执行入口在 [MainRunEntries]。本类只负责生命周期、View 绑定与协作类的编排。
 */
class MainActivity : AppCompatActivity(), MainHost {

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs
        get() = appContainer.logs

    /** 容器持有的运行协调器（实时状态 / 排队集合），替代 v1 的全局 RunStatus。 */
    private val runCtl: RunCoordinator
        get() = appContainer.run

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: ConfigStore
    private lateinit var profileStore: ProfileStore

    private val vm: MainViewModel by lazy {
        ViewModelProvider(this, MainViewModel.factory()).get(MainViewModel::class.java)
    }
    private val permissions by lazy { MainPermissions(this, this, ::refreshPermissions) }
    private val logView by lazy { LogView(binding.svLog, binding.tvLog, vm) }
    private val dialogs by lazy { MainDialogs(this, profileStore, runCtl, vm, this) }
    private val entries by lazy {
        MainRunEntries(this, store, profileStore, runCtl, dialogs, this, ::readConnection)
    }
    private val connections by lazy {
        MainConnections(
            this, store, dialogs, this, ::readConnection,
            applyShare = { binding.etShare.setText(it) },
            applyHost = { binding.etHost.setText(it) },
            onSaved = ::renderProfiles,
            binding.btnTest, binding.btnDetect, binding.btnScanLan,
        )
    }
    private val cards by lazy {
        ProfileCards(
            this, binding.llProfiles, binding.tvProfileEmpty, binding.svPage,
            runCtl, store, profileStore, vm, this,
            loadHistory = { HistoryStore(this).list() },
            onRunNow = { id -> entries.runProfileNow(id) },
            onMore = { dialogs.openProfileMenu(it) },
        )
    }
    private val status by lazy {
        StatusCards(
            binding.tvStatusTitle, binding.tvStatusDetail,
            binding.btnTopPause, binding.btnTopStop, binding.pbTopRun,
        )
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
        logView.bindGestures()
        logs.log("界面已启动 · v${versionName()} · Android ${Build.VERSION.RELEASE}")
        collectLogs()
        collectBackupEvents()
        collectRunState()
        collectQueued()
        CrashLog.showLastIfAny(this, { logs.log(it) }, { toast(it) })
        permissions.requestNotificationPermissionIfNeeded()
    }

    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    override fun onResume() {
        super.onResume()
        renderProfiles()
        refreshStatus()
        refreshPermissions()
        dialogs.checkPendingDedup()
        if (store.serviceEnabled) {
            // 直接走门禁：可达才拉起，不可达就保持休眠。
            // 不能无条件 start() 再被引擎门禁停掉——那种"启动即停"会撞上系统
            // FGS 启动超时窗口，是 ForegroundServiceDidNotStartInTimeException 的根源。
            runCatching { scheduler.onNetworkChanged(this, "界面恢复", triggerBackup = false) }
        }
    }

    override fun onStart() {
        super.onStart()
        entries.runAutoOnOpen(vm)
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
        binding.btnSaveConn.setOnClickListener { connections.save() }
        binding.btnTest.setOnClickListener { connections.test() }
        binding.btnDetect.setOnClickListener { connections.detectShares() }

        binding.btnNewProfile.setOnClickListener {
            startActivity(ProfileActivity.newIntent(this, null))
        }
        binding.btnRunAll.setOnClickListener { entries.runAllEnabledNow() }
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
                // 连上后由调度器自动恢复。这里只给中性提示，不承诺"已常驻"。
                scheduler.onNetworkChanged(this, "开启后台服务", triggerBackup = false)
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

        permissions.bindClicks(
            binding.rowPermMedia, binding.rowPermNotif, binding.rowPermBattery, binding.rowPermLocation
        )
        binding.btnScanLan.setOnClickListener { connections.scanLan() }
    }

    /** 开启后台自动备份时主动体检一次，避免「开了但系统不让跑」的静默失败。 */
    private fun promptPermissionsIfNeeded() {
        val message = permissions.pendingPrompt() ?: return
        AlertDialog.Builder(this)
            .setTitle("后台权限体检")
            .setMessage(message)
            .setPositiveButton("查看") { _, _ ->
                binding.svPage.post { binding.svPage.smoothScrollTo(0, binding.cardPerm.top) }
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    /** 后台权限体检卡：每次回到首页刷新，用户从系统设置返回后立即看到最新状态。 */
    private fun refreshPermissions() {
        val items = permissions.report()
        binding.tvPermSummary.text = PermissionReport.summary(items)
        items.firstOrNull { it.key == "media" }?.let { bindPermState(binding.tvPermMediaState, it) }
        items.firstOrNull { it.key == "notifications" }?.let { bindPermState(binding.tvPermNotifState, it) }
        items.firstOrNull { it.key == "battery" }?.let { bindPermState(binding.tvPermBatteryState, it) }
        items.firstOrNull { it.key == "location" }?.let { bindPermState(binding.tvPermLocationState, it) }
    }

    private fun bindPermState(view: android.widget.TextView, item: PermissionReport.Item) {
        view.text = item.state
        view.setTextColor(if (item.ok) MainColors.PERM_OK else MainColors.PERM_MISSING)
    }

    private fun renderProfiles() {
        cards.render()
    }

    /**
     * 订阅运行中的实时进度。
     *
     * 以前界面只在 `appContainer.finished.finishedAt`（结束）时刷新一次，所以一个几百 MB
     * 的视频传了两分钟，卡片仍然写着「空闲」——用户以为任务没跑。
     * 现在状态由 RunCoordinator 以 150ms 节流推送，卡片和顶部状态卡跟着走。
     */
    private fun collectRunState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                runCtl.live.collect { live -> applyRunState(live) }
            }
        }
    }

    /** 排队状态单独订阅：执行中再点别的任务不会丢，但必须让用户看见"已排队"。 */
    private fun collectQueued() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                runCtl.queued.collect { applyRunState(runCtl.live.value) }
            }
        }
    }

    private fun applyRunState(live: RunState?) {
        cards.applyLive(live)
        if (live != null) {
            status.showRunning(live)
        } else {
            refreshStatus()
        }
    }

    private fun collectLogs() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                logs.lines.collect { lines -> logView.render(lines) }
            }
        }
    }

    /** 备份结束时刷新状态卡与任务卡片，避免界面停留在旧结果。 */
    private fun collectBackupEvents() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                appContainer.finished.finishedAt.drop(1).collect {
                    refreshStatus()
                    renderProfiles()
                    dialogs.checkPendingDedup()
                }
            }
        }
    }

    private fun refreshStatus() {
        // 正在跑的时候顶部不显示"上次备份"，否则会把实时进度盖掉
        val live = runCtl.live.value
        if (live != null) {
            status.showRunning(live)
            return
        }
        status.showIdleControls()

        val latest = try {
            HistoryStore(this).latest()
        } catch (e: CorruptDataException) {
            reportCorrupt("备份记录", e)
            status.showCorrupt("备份记录损坏")
            return
        }
        if (latest == null) {
            val profileCount = try {
                profileStore.list().size
            } catch (e: CorruptDataException) {
                reportCorrupt("任务配置", e)
                status.showCorrupt("任务配置损坏")
                return
            }
            // 不能只看「没有记录」就说「先添加任务」——离线被门禁拦截时任务有配置但从没执行，
            // 同样没有记录。按任务数区分，避免误导。
            val (title, detail) = StatusCardText.noHistory(profileCount)
            status.showNoHistory(title, detail)
            return
        }
        status.showLast(latest)
    }

    override fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun log(message: String) {
        logs.log(message)
    }

    override fun guarded(entry: RunGateDecision.Entry, action: () -> Unit) {
        entries.guarded(entry, action)
    }

    override fun runProfileNow(profileId: String, full: Boolean) {
        entries.runProfileNow(profileId, full)
    }

    override fun onProfilesChanged() {
        renderProfiles()
        refreshStatus()
    }

    /**
     * 数据文件损坏的统一提示：日志留细节，界面只弹一次（避免每次重建/返回首页都弹），
     * 并写明原文件与 .corrupt 副本都在——数据没有被清空，后续操作也不会把它覆盖成空。
     */
    override fun reportCorrupt(what: String, error: Throwable) {
        logs.log("${what}读取失败：${error.javaClass.simpleName} ${error.message}")
        if (!vm.corruptNotified) {
            vm.corruptNotified = true
            toast("${what}已损坏（原文件与 .corrupt 副本已保留）")
        }
    }
}
