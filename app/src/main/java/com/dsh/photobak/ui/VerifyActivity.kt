package com.dsh.photobak.ui

import com.dsh.photobak.appContainer
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.dsh.photobak.backup.BackupService
import com.dsh.photobak.data.BackupIndex
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.databinding.ActivityVerifyBinding
import com.dsh.photobak.scan.AlbumScanner
import com.dsh.photobak.scan.SourceScanner
import com.dsh.photobak.smb.SmbClient
import com.dsh.photobak.util.BackupVerify
import com.dsh.photobak.util.IndexScope
import com.dsh.photobak.util.Parallel
import com.dsh.photobak.domain.path.RemotePath
import com.dsh.photobak.util.SmbErrors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「校验备份」维护页：检查已备份文件在远端是否完整（快速/完整），
 * 发现缺失或内容不符时「只补不删」——移除对应索引并触发增量补传。
 */
class VerifyActivity : AppCompatActivity() {

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs
        get() = appContainer.logs


    private lateinit var binding: ActivityVerifyBinding
    private lateinit var profileId: String
    private var verifying = false
    private var lastReport: BackupVerify.Report? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVerifyBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        profileId = intent.getStringExtra(EXTRA_PROFILE_ID).orEmpty()
        val profile = runCatching { ProfileStore(this).find(profileId) }.getOrNull()
        if (profile == null) {
            toast("任务不存在或配置损坏")
            finish()
            return
        }
        binding.toolbar.title = "校验备份 · ${profile.name.ifBlank { "未命名任务" }}"

        binding.btnVerifyStart.setOnClickListener { startVerify() }
        binding.btnVerifyFix.setOnClickListener { confirmFix() }
    }

    private fun startVerify() {
        if (verifying) return
        verifying = true
        setBusy(true)
        val mode = if (binding.chipFull.isChecked) BackupVerify.Mode.FULL else BackupVerify.Mode.FAST
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { verify(mode) } }
            verifying = false
            setBusy(false)
            result.onSuccess { report ->
                lastReport = report
                binding.tvVerifySummary.text = report.summary()
                binding.tvVerifyDetails.text = report.detailText()
                val fixable = report.needsReupload.size
                binding.btnVerifyFix.isEnabled = fixable > 0
                binding.btnVerifyFix.text =
                    if (fixable > 0) "补传缺失/不符项（$fixable）" else "无需补传"
                logs.log("校验备份：${report.summary()}")
                if (report.problems.isNotEmpty()) {
                    logs.log("校验备份明细：\n" + report.detailText(40))
                }
            }.onFailure { error ->
                val friendly = SmbErrors.describe(error)
                binding.tvVerifySummary.text = "校验失败：${friendly.text}"
                binding.tvVerifyDetails.text = friendly.withDetail
                binding.btnVerifyFix.isEnabled = false
                logs.log("校验备份失败：${friendly.text}（${friendly.detail}）")
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        binding.pbVerify.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnVerifyStart.isEnabled = !busy
        binding.chipFast.isEnabled = !busy
        binding.chipFull.isEnabled = !busy
        if (busy) {
            binding.btnVerifyFix.isEnabled = false
            binding.tvVerifySummary.text = "正在校验…"
            binding.tvVerifyDetails.text = ""
        }
    }

    private fun verify(mode: BackupVerify.Mode): BackupVerify.Report {
        val profile = ProfileStore(this).find(profileId)
            ?: throw IllegalStateException("任务不存在")
        val connection = ConfigStore(this).loadConnection()
        if (!connection.isValid) throw IllegalStateException("连接信息不完整：请先在首页填写并保存 SMB 连接")
        val files = when (profile.sourceKind) {
            SourceKind.ALBUM -> AlbumScanner(this, logs::log).scan(profile.albumId, profile.includeVideos)
            SourceKind.FOLDER -> SourceScanner(this, logs::log).scan(
                Uri.parse(profile.sourceTreeUri), profile.includeVideos
            )
        }
        val index = BackupIndex(this, profile.id, IndexScope.of(profile), logs::log)
        val indexed = files.filter { index.contains(it.indexKey) }
        val pendingLocal = files.size - indexed.size
        val targets = indexed.map {
            BackupVerify.Target(
                key = it.indexKey,
                remoteName = it.remoteName(),
                size = it.size,
                lastModified = it.lastModified,
                hash = index.hashOf(it.indexKey),
            )
        }
        if (targets.isEmpty()) {
            return BackupVerify.Report(mode, 0, 0, emptyList(), pendingLocal)
        }
        val smb = SmbClient(connection, logs::log)
        val share = smb.resolveShare()
        val report = when (mode) {
            BackupVerify.Mode.FAST -> fastVerify(smb, share, profile, targets)
            BackupVerify.Mode.FULL -> fullVerify(smb, share, profile, targets)
        }
        return report.copy(pendingLocal = pendingLocal)
    }

    /**
     * 快速校验：先并行列完所有目标目录（最多 [VERIFY_THREADS] 路），再交给纯逻辑比对。
     * 分层布局下目标分散在几十个目录里，串行列目录的耗时 = 目录数 × 网络往返。
     */
    private fun fastVerify(
        smb: SmbClient,
        share: String,
        profile: BackupProfile,
        targets: List<BackupVerify.Target>,
    ): BackupVerify.Report {
        val groups = targets.groupBy {
            RemotePath.join(
                profile.remoteDir.trim().trim('/'),
                RemotePath.subDir(profile.layout, it.lastModified),
            )
        }
        val dirs = groups.keys.toList()
        val listings = java.util.concurrent.ConcurrentHashMap<String, BackupVerify.DirSizes>()
        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        Parallel.map(dirs, VERIFY_THREADS) { dir ->
            val res = runCatching { smb.listFileSizes(share, dir) }
                .getOrDefault(BackupVerify.DirSizes.Unknown)
            listings[dir] = res
            val done = completed.addAndGet(groups[dir].orEmpty().size)
            runOnUiThread {
                if (!isFinishing) binding.tvVerifySummary.text = "正在校验 $done/${targets.size}…"
            }
        }
        return BackupVerify.fast(
            targets, profile.remoteDir, profile.layout,
            listDir = { dir -> listings[dir] ?: BackupVerify.DirSizes.Unknown },
        )
    }

    /**
     * 完整校验：读回并计算 SHA-256 是带宽/往返混合瓶颈，多路并发读回可把
     * 等待往返的时间叠加起来（设备端单连接常跑不满 Wi-Fi）。
     */
    private fun fullVerify(
        smb: SmbClient,
        share: String,
        profile: BackupProfile,
        targets: List<BackupVerify.Target>,
    ): BackupVerify.Report {
        val paths = targets.map { BackupVerify.pathFor(profile.remoteDir, profile.layout, it) }
        val readbacks = java.util.concurrent.ConcurrentHashMap<String, BackupVerify.ReadBack>()
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        Parallel.map(paths, VERIFY_THREADS) { path ->
            val rb = try {
                val digest = smb.digest(share, path)
                if (digest == null) BackupVerify.ReadBack.Missing
                else BackupVerify.ReadBack.Ok(digest.size, digest.sha256)
            } catch (t: Throwable) {
                BackupVerify.ReadBack.Failed(SmbErrors.describe(t).text)
            }
            readbacks[path] = rb
            val count = done.incrementAndGet()
            runOnUiThread {
                if (!isFinishing) binding.tvVerifySummary.text = "正在校验 $count/${paths.size}…"
            }
        }
        return BackupVerify.full(
            targets, profile.remoteDir, profile.layout,
            read = { path -> readbacks[path] ?: BackupVerify.ReadBack.Failed("未读取到校验结果") },
        )
    }

    private fun confirmFix() {
        val report = lastReport ?: return
        val keys = report.needsReupload.map { it.key }
        if (keys.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("补传缺失/不符项")
            .setMessage(
                "将从增量索引中移除这 ${keys.size} 项，并立即执行一次增量备份：" +
                    "只会上传缺失或与本地不一致的文件，不会删除远端任何文件。"
            )
            .setPositiveButton("补传") { _, _ -> fix(keys) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun fix(keys: List<String>) {
        setBusy(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val profile = ProfileStore(this@VerifyActivity).find(profileId)
                        ?: throw IllegalStateException("任务不存在")
                    val index = BackupIndex(this@VerifyActivity, profile.id, IndexScope.of(profile), logs::log)
                    keys.forEach { index.remove(it) }
                    index.flush()
                    keys.size
                }
            }
            setBusy(false)
            result.onSuccess { removed ->
                logs.log("校验备份：已移除 $removed 条异常索引记录，开始补传（不删除远端文件）")
                binding.tvVerifySummary.text = "已移除 $removed 条异常记录并已加入补传；完成后可再次校验确认"
                binding.btnVerifyFix.isEnabled = false
                BackupService.startProfile(this@VerifyActivity, profileId)
                toast("已开始补传 $removed 项（不删除远端文件）")
            }.onFailure { error ->
                val friendly = SmbErrors.describe(error)
                binding.tvVerifySummary.text = "补传准备失败：${friendly.text}"
                logs.log("校验备份补传失败：${friendly.text}")
            }
        }
    }

    private fun toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val EXTRA_PROFILE_ID = "profile_id"
        /** 校验时并行读远端（列目录/读回）的线程数：SMB 往返时延占主导，4 路足够。 */
        private const val VERIFY_THREADS = 4

        fun intent(context: Context, profileId: String): Intent =
            Intent(context, VerifyActivity::class.java).apply {
                putExtra(EXTRA_PROFILE_ID, profileId)
            }
    }
}
