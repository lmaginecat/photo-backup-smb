package com.dsh.photobak.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dsh.photobak.scheduler
import com.dsh.photobak.R
import com.dsh.photobak.appContainer
import com.dsh.photobak.backup.BackupService
import com.dsh.photobak.backup.ScheduleWorker
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.core.state.RunState
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.domain.model.ConflictPolicy
import com.dsh.photobak.domain.model.Layout
import com.dsh.photobak.domain.model.SourceKind
import com.dsh.photobak.domain.run.RunGateDecision
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.CorruptDataException
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.databinding.ActivityProfileBinding
import com.dsh.photobak.ui.profile.ProfileHost
import com.dsh.photobak.ui.profile.ProfilePickers
import com.dsh.photobak.ui.profile.ProfileViewModel
import com.dsh.photobak.ui.profile.ScheduleDialog
import com.dsh.photobak.util.IndexScope
import com.dsh.photobak.util.TreeUris
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 新建 / 编辑一份备份配置文件。表单状态与文案/校验在 [ProfileViewModel]（跨旋转存活）；
 * 源选择与 Wi-Fi 绑定在 [ProfilePickers]；定时窗口弹窗在 [ScheduleDialog]；
 * 本类只负责控件回填、BackupProfile 组装与保存/删除编排。
 */
class ProfileActivity : AppCompatActivity(), ProfileHost {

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

    private val vm: ProfileViewModel by lazy {
        ViewModelProvider(this, ProfileViewModel.factory()).get(ProfileViewModel::class.java)
    }
    private val pickers by lazy { ProfilePickers(this, vm, configStore, this) }
    private val scheduleDialog by lazy { ScheduleDialog(this, vm, this) }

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
            vm.loadFrom(existing)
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
            binding.etMaxPerRun.setText(existing.maxPerRun.toString())
            binding.etRetry.setText(existing.retryCount.toString())
            checkConflict(existing.conflict)
            binding.btnDelete.visibility = View.VISIBLE
        } else {
            binding.toolbar.title = "新建任务"
            binding.swWifi.isChecked = true
            binding.swParallel.isChecked = true
            binding.etMaxPerRun.setText("300")
            binding.etRetry.setText("2")
            checkConflict(ConflictPolicy.SKIP)
        }

        if (vm.sourceKind == SourceKind.FOLDER && vm.sourceLabel.isBlank() && vm.sourceTreeUri.isNotBlank()) {
            vm.sourceLabel = TreeUris.label(Uri.parse(vm.sourceTreeUri))
        }
        updateSourceViews()
        updateRemoteViews()
        updateLayoutViews()
        updateScheduleViews()
        updateWifiViews()

        binding.btnPickSource.setOnClickListener { pickers.pickSource() }
        binding.btnPickAlbum.setOnClickListener { pickers.pickAlbum(binding.swVideos.isChecked) }
        binding.btnPickRemote.setOnClickListener { pickers.pickRemote(vm.remoteDir) }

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
        binding.rowSchedule.setOnClickListener { scheduleDialog.editSchedule() }
        binding.btnBindWifi.setOnClickListener { pickers.requestBindWifi() }
        binding.btnClearWifi.setOnClickListener {
            vm.wifiSsid = ""
            updateWifiViews()
            toast("已清除 Wi-Fi 绑定（保存任务后生效）")
        }
        bindRunBanner()
    }

    private fun updateScheduleViews() {
        val enabled = binding.swSchedule.isChecked
        binding.tvSchedule.text = vm.scheduleText(enabled)
        binding.tvScheduleAction.text = vm.scheduleActionText(enabled)
    }

    private fun updateWifiViews() {
        binding.tvWifiSsid.text = vm.wifiText()
        binding.btnClearWifi.visibility =
            if (vm.wifiSsid.isBlank()) View.GONE else View.VISIBLE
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
        binding.tvSource.text = vm.sourceText()
        binding.tvSourceHint.text = vm.sourceHint()
    }

    private fun updateRemoteViews() {
        val connection = configStore.loadConnection()
        binding.tvRemote.text = if (vm.remoteDir.isBlank()) "共享根目录" else vm.remoteDir
        binding.tvRemoteHint.text = connection.uncPath(vm.remoteDir)
    }

    private fun updateLayoutViews() {
        binding.tvLayout.text = vm.layout.label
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
                options.indexOf(vm.layout)
            ) { dialog, which ->
                vm.layout = options[which]
                updateLayoutViews()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun save() {
        val name = binding.etName.text?.toString()?.trim().orEmpty()
        vm.validateName(name)?.let { toast(it); return }
        vm.validateSource()?.let { toast(it); return }

        val maxPerRun = binding.etMaxPerRun.text?.toString()?.trim()?.toIntOrNull()
            ?.takeIf { it > 0 } ?: 300
        val retry = binding.etRetry.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(0, 5) ?: 2

        val profile = BackupProfile(
            id = profileId ?: UUID.randomUUID().toString(),
            name = name,
            sourceKind = vm.sourceKind,
            sourceTreeUri = if (vm.sourceKind == SourceKind.FOLDER) vm.sourceTreeUri else "",
            albumId = if (vm.sourceKind == SourceKind.ALBUM) vm.albumId else 0L,
            albumName = if (vm.sourceKind == SourceKind.ALBUM) vm.albumName else "",
            sourceLabel = when (vm.sourceKind) {
                SourceKind.ALBUM -> "相册 · ${vm.albumName}"
                SourceKind.FOLDER -> vm.sourceLabel
            },
            remoteDir = vm.remoteDir.trim('/'),
            includeVideos = binding.swVideos.isChecked,
            wifiOnly = binding.swWifi.isChecked,
            chargingOnly = binding.swCharging.isChecked,
            autoEnabled = binding.swAuto.isChecked,
            autoOnOpen = binding.swAutoOpen.isChecked,
            maxPerRun = maxPerRun,
            retryCount = retry,
            layout = vm.layout,
            conflict = readConflict(),
            dedup = binding.swDedup.isChecked,
            dedupRecycle = binding.swDedupRecycle.isChecked,
            parallelUpload = binding.swParallel.isChecked,
            wifiSsid = vm.wifiSsid.trim(),
            scheduleEnabled = binding.swSchedule.isChecked,
            scheduleDays = vm.scheduleDays,
            scheduleStartMinute = vm.scheduleStartMinute,
            scheduleWindowHours = vm.scheduleWindowHours,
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
        logs.log(vm.savedLogText(profile))
        if (scopeChanged) { logs.log(ProfileViewModel.scopeChangedHint(profile.name)) }

        // 勾了「打开 App 时自动执行」就当场跑一次。但**正在跑的那份**不能再踢一次：
        // 本轮用的是开始时的快照，重复请求只会变成"跑完再原样跑一遍"。
        if (running) {
            logs.log("「${profile.name}」正在执行中，本次保存不重复启动；修改在下次执行生效")
        } else if (profile.autoOnOpen) {
            runAfterEnableGate(profile, otherRunning)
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

    /** 同样过服务器门禁：连不到就不启动（也不写历史），日志说明原因；不额外 toast 覆盖「已保存」提示。 */
    private fun runAfterEnableGate(profile: BackupProfile, otherRunning: Boolean) {
        val taskName = profile.name
        lifecycleScope.launch {
            val reachable = withContext(Dispatchers.IO) {
                scheduler.isReachable(this@ProfileActivity)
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

    override fun log(message: String) {
        logs.log(message)
    }

    override fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun refreshSourceViews() = updateSourceViews()

    override fun refreshRemoteViews() = updateRemoteViews()

    override fun refreshWifiViews() = updateWifiViews()

    override fun refreshWifiViewsPost() {
        binding.tvWifiSsid.post { updateWifiViews() }
    }

    override fun onScheduleApplied() {
        binding.swSchedule.isChecked = true
        updateScheduleViews()
    }

    companion object {
        private const val EXTRA_ID = "profile_id"

        fun newIntent(context: Context, profileId: String?): Intent =
            Intent(context, ProfileActivity::class.java).apply {
                if (profileId != null) putExtra(EXTRA_ID, profileId)
            }
    }
}
