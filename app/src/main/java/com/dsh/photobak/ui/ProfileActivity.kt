package com.dsh.photobak.ui

import android.Manifest
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dsh.photobak.R
import com.dsh.photobak.appContainer
import com.dsh.photobak.backup.BackupService
import com.dsh.photobak.backup.NetworkGate
import com.dsh.photobak.backup.ScheduleWorker
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.domain.model.ConflictPolicy
import com.dsh.photobak.domain.model.Layout
import com.dsh.photobak.domain.model.SourceKind
import com.dsh.photobak.domain.run.RunGateDecision
import com.dsh.photobak.domain.schedule.ScheduleWindow
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.CorruptDataException
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.databinding.ActivityProfileBinding
import com.dsh.photobak.util.IndexScope
import com.dsh.photobak.util.TreeUris
import com.dsh.photobak.util.WifiSsid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 新建 / 编辑一份备份配置文件。
 *
 * 源有两条路径，都不允许手填：
 * - 相册：跳到 [AlbumPickerActivity] 从系统媒体库里点选，免去逐级进目录；
 * - 目录：调用系统目录选择器（SAF）并持久化授权，覆盖没有被登记成相册的目录。
 */
class ProfileActivity : AppCompatActivity() {

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs
        get() = appContainer.logs


    /** 容器持有的运行协调器（实时状态 / 改名同步），替代 v1 的全局 RunStatus。 */
    private val runCtl: RunCoordinator
        get() = appContainer.run

    private lateinit var binding: ActivityProfileBinding
    private lateinit var profileStore: ProfileStore
    private lateinit var configStore: ConfigStore

    private var profileId: String? = null

    /** 打开编辑页时的原始配置；保存时用它判断"改了什么"。 */
    private var original: BackupProfile? = null
    private var sourceKind: SourceKind = SourceKind.FOLDER
    private var sourceTreeUri: String = ""
    private var sourceLabel: String = ""
    private var albumId: Long = 0L
    private var albumName: String = ""
    private var remoteDir: String = ""
    private var layout: Layout = Layout.FLAT
    private var wifiSsid: String = ""
    private var scheduleDays: String = ScheduleWindow.formatDays(ScheduleWindow.ALL_DAYS)
    private var scheduleStartMinute: Int = ScheduleWindow.DEFAULT_START_MINUTE
    private var scheduleWindowHours: Int = ScheduleWindow.DEFAULT_WINDOW_HOURS

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.any { it }) {
            bindCurrentWifi()
        } else {
            toast("未授予定位权限，无法读取当前 Wi-Fi 名称")
        }
        binding.tvWifiSsid.post { updateWifiViews() }
    }

    private val pickSource =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@registerForActivityResult
            if (!TreeUris.persistRead(this, uri)) {
                logs.log("警告：未能持久化目录授权，重启后可能需要重新选择")
            }
            sourceKind = SourceKind.FOLDER
            sourceTreeUri = uri.toString()
            sourceLabel = TreeUris.label(uri)
            // 切到目录源时清空相册字段，避免保存出"两边都有值"的混合配置
            albumId = 0L
            albumName = ""
            updateSourceViews()
            logs.log("已选择源目录：$sourceLabel")
        }

    private val pickAlbum =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val id = data.getLongExtra(AlbumPickerActivity.EXTRA_ALBUM_ID, 0L)
            // 0 = 未选择。注意不能写 `<= 0`：bucketId 是路径哈希，负数完全合法。
            if (id == 0L) return@registerForActivityResult

            sourceKind = SourceKind.ALBUM
            albumId = id
            albumName = data.getStringExtra(AlbumPickerActivity.EXTRA_ALBUM_NAME).orEmpty()
            sourceTreeUri = ""
            sourceLabel = ""
            updateSourceViews()
            logs.log("已选择相册：$albumName")
        }

    private val pickRemote =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            remoteDir = data.getStringExtra(RemoteDirPickerActivity.EXTRA_PATH).orEmpty()
            val share = data.getStringExtra(RemoteDirPickerActivity.EXTRA_SHARE).orEmpty()

            if (share.isNotBlank()) {
                val connection = configStore.loadConnection()
                if (share != connection.share) {
                    configStore.saveConnection(connection.copy(share = share))
                    logs.log("共享名已更新为 $share")
                }
            }
            updateRemoteViews()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        profileStore = ProfileStore(this)
        configStore = ConfigStore(this)

        profileId = intent.getStringExtra(EXTRA_ID)
        val existing = try {
            profileId?.let { profileStore.find(it) }
        } catch (e: CorruptDataException) {
            // 配置损坏时不能进入编辑页再"保存覆盖"——先明确报错退出，保留原文件
            logs.log("任务配置读取失败：${e.javaClass.simpleName} ${e.message}")
            toast("任务配置已损坏（原文件与 .corrupt 副本已保留）")
            finish()
            return
        }
        original = existing
        if (existing != null) {
            binding.toolbar.title = "编辑任务"
            binding.etName.setText(existing.name)
            sourceKind = existing.sourceKind
            sourceTreeUri = existing.sourceTreeUri
            sourceLabel = existing.sourceLabel
            albumId = existing.albumId
            albumName = existing.albumName
            remoteDir = existing.remoteDir
            layout = existing.layout
            binding.swVideos.isChecked = existing.includeVideos
            binding.swWifi.isChecked = existing.wifiOnly
            binding.swCharging.isChecked = existing.chargingOnly
            binding.swAuto.isChecked = existing.autoEnabled
            binding.swAutoOpen.isChecked = existing.autoOnOpen
            binding.swDedup.isChecked = existing.dedup
            binding.swDedupRecycle.isChecked = existing.dedupRecycle
            binding.swDedupRecycle.isEnabled = existing.dedup
            binding.swParallel.isChecked = existing.parallelUpload
            binding.swSchedule.isChecked = existing.scheduleEnabled
            wifiSsid = existing.wifiSsid
            scheduleDays = existing.scheduleDays
            scheduleStartMinute = existing.scheduleStartMinute
            scheduleWindowHours = existing.scheduleWindowHours
            binding.etMaxPerRun.setText(existing.maxPerRun.toString())
            binding.etRetry.setText(existing.retryCount.toString())
            checkConflict(existing.conflict)
            binding.btnDelete.visibility = android.view.View.VISIBLE
        } else {
            binding.toolbar.title = "新建任务"
            binding.swWifi.isChecked = true
            binding.swParallel.isChecked = true
            binding.etMaxPerRun.setText("300")
            binding.etRetry.setText("2")
            checkConflict(ConflictPolicy.SKIP)
        }

        if (sourceKind == SourceKind.FOLDER && sourceLabel.isBlank() && sourceTreeUri.isNotBlank()) {
            sourceLabel = TreeUris.label(Uri.parse(sourceTreeUri))
        }
        updateSourceViews()
        updateRemoteViews()
        updateLayoutViews()
        updateScheduleViews()
        updateWifiViews()

        binding.btnPickSource.setOnClickListener { pickSource.launch(null) }

        binding.btnPickAlbum.setOnClickListener {
            pickAlbum.launch(AlbumPickerActivity.intent(this, binding.swVideos.isChecked))
        }

        binding.btnPickRemote.setOnClickListener {
            val connection = configStore.loadConnection()
            if (!connection.isValid) {
                toast("请先在首页填写并保存 SMB 连接信息")
                return@setOnClickListener
            }
            pickRemote.launch(RemoteDirPickerActivity.intent(this, connection, remoteDir))
        }

        binding.rowLayout.setOnClickListener { chooseLayout() }
        binding.btnSave.setOnClickListener { save() }
        binding.btnDelete.setOnClickListener { confirmDelete() }
        binding.swDedup.setOnCheckedChangeListener { _, checked ->
            binding.swDedupRecycle.isEnabled = checked
        }
        // 新建任务默认开启回收站；编辑已有任务时按保存值回填
        if (existing == null) binding.swDedupRecycle.isChecked = true
        binding.swDedupRecycle.isEnabled = binding.swDedup.isChecked
        binding.swSchedule.setOnCheckedChangeListener { _, _ -> updateScheduleViews() }
        binding.rowSchedule.setOnClickListener { editSchedule() }
        binding.btnBindWifi.setOnClickListener { requestBindWifi() }
        binding.btnClearWifi.setOnClickListener {
            wifiSsid = ""
            updateWifiViews()
            toast("已清除 Wi-Fi 绑定（保存任务后生效）")
        }
        bindRunBanner()
    }

    private fun updateScheduleViews() {
        val enabled = binding.swSchedule.isChecked
        binding.tvSchedule.text = if (enabled) {
            ScheduleWindow.describe(
                ScheduleWindow.parseDays(scheduleDays), scheduleStartMinute, scheduleWindowHours
            )
        } else {
            "未启用（点此设置）"
        }
        binding.tvScheduleAction.text = if (enabled) "更改" else "设置"
    }

    private fun updateWifiViews() {
        binding.tvWifiSsid.text = if (wifiSsid.isBlank()) {
            "Wi-Fi 绑定：未绑定（不限制 Wi-Fi 名称）"
        } else {
            "Wi-Fi 绑定：$wifiSsid（仅在该 Wi-Fi 下自动备份）"
        }
        binding.btnClearWifi.visibility = if (wifiSsid.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun requestBindWifi() {
        if (WifiSsid.hasPermission(this)) {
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
        val ssid = WifiSsid.current(this)
        if (ssid == null) {
            toast("无法读取当前 Wi-Fi 名称：请确认已连接 Wi-Fi、开启系统定位并授予定位权限")
            return
        }
        wifiSsid = ssid
        updateWifiViews()
        logs.log("已绑定当前 Wi-Fi：$ssid")
        toast("已绑定：$ssid（保存任务后生效）")
    }

    private fun editSchedule() {
        val checked = ScheduleWindow.parseDays(scheduleDays).ifEmpty { ScheduleWindow.ALL_DAYS }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val boxes = ArrayList<CheckBox>()
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (day in 1..7) {
            val cb = CheckBox(this).apply {
                text = ScheduleWindow.dayLabel(day)
                isChecked = day in checked
                textSize = 13f
            }
            boxes += cb
            (if (day <= 4) row1 else row2).addView(cb)
        }
        box.addView(row1)
        box.addView(row2)
        val etStart = EditText(this).apply {
            hint = "开始时间（HH:mm，如 02:00）"
            setText(ScheduleWindow.formatTime(scheduleStartMinute))
            textSize = 14f
        }
        val etHours = EditText(this).apply {
            hint = "窗口时长（1–6 小时）"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(scheduleWindowHours.toString())
            textSize = 14f
        }
        box.addView(etStart)
        box.addView(etHours)

        val dialog = AlertDialog.Builder(this)
            .setTitle("定时窗口")
            .setView(box)
            .setPositiveButton("确定", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val days = boxes.mapIndexedNotNull { index, cb -> if (cb.isChecked) index + 1 else null }.toSet()
                if (days.isEmpty()) {
                    toast("至少选择一天")
                    return@setOnClickListener
                }
                val start = ScheduleWindow.parseTime(etStart.text?.toString().orEmpty())
                if (start == null) {
                    toast("开始时间格式应为 HH:mm，如 02:00")
                    return@setOnClickListener
                }
                val hours = etHours.text?.toString()?.trim()?.toIntOrNull()
                if (hours == null || hours !in ScheduleWindow.MIN_HOURS..ScheduleWindow.MAX_HOURS) {
                    toast("窗口时长需为 ${ScheduleWindow.MIN_HOURS}–${ScheduleWindow.MAX_HOURS} 小时")
                    return@setOnClickListener
                }
                scheduleDays = ScheduleWindow.formatDays(days)
                scheduleStartMinute = start
                scheduleWindowHours = hours
                binding.swSchedule.isChecked = true
                updateScheduleViews()
                logs.log("定时窗口已设置：${ScheduleWindow.describe(days, start, hours)}")
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /**
     * 执行态横幅：任务在跑的时候允许进来改，但要清楚区分"跑的是谁、改的是谁"。
     * 点横幅回到列表看实时进度——这样"查看执行中的任务"和"编辑另一个任务"是两条
     * 互不阻塞的路，不必等前一个跑完。
     */
    private fun bindRunBanner() {
        binding.cardRunBanner.setOnClickListener { finish() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                runCtl.live.collect { renderRunBanner(it) }
            }
        }
    }

    private fun renderRunBanner(live: RunState?) {
        val banner = RunBannerText.of(live, profileId)
        binding.cardRunBanner.isVisible = banner != null
        if (banner == null) return
        binding.tvRunBannerTitle.text = banner.title
        binding.tvRunBannerDetail.text = banner.detail
        binding.tvRunBannerAction.text = banner.action
    }

    private fun updateSourceViews() {
        binding.tvSource.text = when {
            sourceKind == SourceKind.ALBUM && albumName.isNotBlank() -> "相册 · $albumName"
            sourceKind == SourceKind.FOLDER && sourceLabel.isNotBlank() -> sourceLabel
            sourceKind == SourceKind.FOLDER && sourceTreeUri.isNotBlank() -> sourceTreeUri
            else -> "未选择"
        }
        binding.tvSourceHint.text = when (sourceKind) {
            SourceKind.ALBUM -> "来自系统相册，可在目标目录里做增量对比"
            SourceKind.FOLDER -> "来自系统目录选择器，可指定相册之外的任意目录"
        }
    }

    private fun updateRemoteViews() {
        val connection = configStore.loadConnection()
        binding.tvRemote.text = if (remoteDir.isBlank()) "共享根目录" else remoteDir
        binding.tvRemoteHint.text = connection.uncPath(remoteDir)
    }

    private fun updateLayoutViews() {
        binding.tvLayout.text = layout.label
    }

    private fun checkConflict(policy: ConflictPolicy) {
        when (policy) {
            ConflictPolicy.SKIP -> binding.chipSkip.isChecked = true
            ConflictPolicy.OVERWRITE -> binding.chipOverwrite.isChecked = true
            ConflictPolicy.RENAME -> binding.chipRename.isChecked = true
        }
    }

    private fun readConflict(): ConflictPolicy = when (binding.chipConflict.checkedChipId) {
        R.id.chipOverwrite -> ConflictPolicy.OVERWRITE
        R.id.chipRename -> ConflictPolicy.RENAME
        else -> ConflictPolicy.SKIP
    }

    private fun chooseLayout() {
        val options = Layout.values()
        AlertDialog.Builder(this)
            .setTitle("保存类型")
            .setSingleChoiceItems(
                options.map { it.label }.toTypedArray(),
                options.indexOf(layout)
            ) { dialog, which ->
                layout = options[which]
                updateLayoutViews()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun save() {
        val name = binding.etName.text?.toString()?.trim().orEmpty()
        if (name.isBlank()) {
            toast("请填写任务名称")
            return
        }
        if (sourceKind == SourceKind.ALBUM && albumId == 0L) {
            toast("请选择要备份的相册")
            return
        }
        if (sourceKind == SourceKind.FOLDER && sourceTreeUri.isBlank()) {
            toast("请选择手机源目录")
            return
        }

        val maxPerRun = binding.etMaxPerRun.text?.toString()?.trim()?.toIntOrNull()
            ?.takeIf { it > 0 } ?: 300
        val retry = binding.etRetry.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(0, 5) ?: 2

        val profile = BackupProfile(
            id = profileId ?: UUID.randomUUID().toString(),
            name = name,
            sourceKind = sourceKind,
            sourceTreeUri = if (sourceKind == SourceKind.FOLDER) sourceTreeUri else "",
            albumId = if (sourceKind == SourceKind.ALBUM) albumId else 0L,
            albumName = if (sourceKind == SourceKind.ALBUM) albumName else "",
            sourceLabel = when (sourceKind) {
                SourceKind.ALBUM -> "相册 · $albumName"
                SourceKind.FOLDER -> sourceLabel
            },
            remoteDir = remoteDir.trim('/'),
            includeVideos = binding.swVideos.isChecked,
            wifiOnly = binding.swWifi.isChecked,
            chargingOnly = binding.swCharging.isChecked,
            autoEnabled = binding.swAuto.isChecked,
            autoOnOpen = binding.swAutoOpen.isChecked,
            maxPerRun = maxPerRun,
            retryCount = retry,
            layout = layout,
            conflict = readConflict(),
            dedup = binding.swDedup.isChecked,
            dedupRecycle = binding.swDedupRecycle.isChecked,
            parallelUpload = binding.swParallel.isChecked,
            wifiSsid = wifiSsid.trim(),
            scheduleEnabled = binding.swSchedule.isChecked,
            scheduleDays = scheduleDays,
            scheduleStartMinute = scheduleStartMinute,
            scheduleWindowHours = scheduleWindowHours,
        )

        val running = runCtl.live.value?.profileId == profile.id
        val otherRunning = runCtl.running && !running
        // 源/目标/结构变了，旧增量清单就不能再用；提前说一声，避免"改了目录却显示已备份"
        val scopeChanged = original?.let { IndexScope.of(it) != IndexScope.of(profile) } == true

        try {
            profileStore.save(profile)
        } catch (t: Throwable) {
            // 写盘失败（含配置文件损坏拒绝覆盖）必须让用户知道，不能显示"已保存"后静默丢失
            logs.log("任务保存失败：${t.javaClass.simpleName} ${t.message}")
            toast("保存失败：配置未能写入，原文件未改动")
            return
        }
        // 改名后顶部状态卡不能还挂着旧名字；不影响历史记录里本次执行的名称
        runCtl.rename(profile.id, profile.name)
        val dedupText = when {
            !profile.dedup -> "）"
            profile.dedupRecycle -> "，跨目录去重开（删除进回收站）" + "）"
            else -> "，跨目录去重开（直接删除）" + "）"
        }
        runCatching { ScheduleWorker.ensureScheduled(this) }
        val triggerText = buildString {
            if (profile.wifiSsid.isNotBlank()) append("，仅限 Wi-Fi「${profile.wifiSsid}」")
            if (profile.scheduleEnabled) {
                append("，定时窗口：")
                append(
                    ScheduleWindow.describe(
                        ScheduleWindow.parseDays(profile.scheduleDays),
                        profile.scheduleStartMinute,
                        profile.scheduleWindowHours,
                    )
                )
            }
            if (!profile.parallelUpload) append("，小文件串行上传")
        }
        logs.log(
            "任务已保存：${profile.name}（${profile.displaySource} → ${profile.remoteDirText}" +
                "，${profile.layout.label}，同名${profile.conflict.label}" + dedupText + triggerText
        )
        if (scopeChanged) {
            logs.log("「${profile.name}」的备份源/目标目录/保存类型已变更，增量清单将在下次执行时重建")
        }

        // 勾了「打开 App 时自动执行」就当场跑一次。但**正在跑的那份**不能再踢一次：
        // 本轮用的是开始时的快照，重复请求只会变成"跑完再原样跑一遍"。
        if (running) {
            logs.log("「${profile.name}」正在执行中，本次保存不重复启动；修改在下次执行生效")
        } else if (profile.autoOnOpen) {
            // 同样过服务器门禁：连不到就不启动（也不写历史），日志说明原因。
            // 这里不额外 toast，避免覆盖正在显示的「已保存」提示。
            val taskName = profile.name
            lifecycleScope.launch {
                val reachable = withContext(Dispatchers.IO) {
                    NetworkGate.isReachable(this@ProfileActivity)
                }
                val decision = RunGateDecision.decide(reachable, RunGateDecision.Entry.ON_ENABLE)
                if (!decision.allowed) {
                    logs.log(decision.message)
                    return@launch
                }
                BackupService.startBatch(
                    this@ProfileActivity,
                    listOf(profile.id),
                    BackupService.TRIGGER_ON_ENABLE,
                )
                logs.log(
                    if (otherRunning) {
                        "「$taskName」已加入执行队列，当前任务结束后开始"
                    } else {
                        "「$taskName」已开启打开 App 自动执行，立即执行一次"
                    }
                )
            }
        }

        toast(
            when {
                running -> "已保存，修改在下次执行生效"
                otherRunning && profile.autoOnOpen -> "已保存，已加入执行队列"
                else -> "已保存"
            }
        )
        finish()
    }

    private fun confirmDelete() {
        val id = profileId ?: return
        val running = runCtl.live.value?.profileId == id
        AlertDialog.Builder(this)
            .setTitle("删除任务")
            .setMessage(
                if (running) {
                    "该任务正在执行中。删除后本次执行仍会继续到结束（不会被中断），" +
                        "历史记录里会保留这一次的结果。\n\n确定删除？"
                } else {
                    "确定删除这个备份任务？已备份到远程的文件不会被删除。"
                }
            )
            .setPositiveButton("删除") { _, _ ->
                try {
                    profileStore.delete(id)
                } catch (t: Throwable) {
                    logs.log("删除任务失败：${t.javaClass.simpleName} ${t.message}")
                    toast("删除失败：配置未能写入，原文件未改动")
                    return@setPositiveButton
                }
                logs.log(if (running) "任务已删除（执行中的这一轮会继续跑完）：${original?.name.orEmpty()}" else "任务已删除")
                runCatching { ScheduleWorker.ensureScheduled(this) }
                finish()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val EXTRA_ID = "profile_id"

        fun newIntent(context: Context, profileId: String?): Intent =
            Intent(context, ProfileActivity::class.java).apply {
                if (profileId != null) putExtra(EXTRA_ID, profileId)
            }
    }
}
