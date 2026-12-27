package com.dsh.photobak.ui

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
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.databinding.ActivityVerifyBinding
import com.dsh.photobak.scan.AlbumScanner
import com.dsh.photobak.scan.SourceScanner
import com.dsh.photobak.smb.SmbClient
import com.dsh.photobak.util.BackupVerify
import com.dsh.photobak.util.IndexScope
import com.dsh.photobak.util.LogBus
import com.dsh.photobak.util.SmbErrors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「校验备份」维护页：检查已备份文件在远端是否完整（快速/完整），
 * 发现缺失或内容不符时「只补不删」——移除对应索引并触发增量补传。
 */
class VerifyActivity : AppCompatActivity() {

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
                LogBus.log("校验备份：${report.summary()}")
                if (report.problems.isNotEmpty()) {
                    LogBus.log("校验备份明细：\n" + report.detailText(40))
                }
            }.onFailure { error ->
                val friendly = SmbErrors.describe(error)
                binding.tvVerifySummary.text = "校验失败：${friendly.text}"
                binding.tvVerifyDetails.text = friendly.withDetail
                binding.btnVerifyFix.isEnabled = false
                LogBus.log("校验备份失败：${friendly.text}（${friendly.detail}）")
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
            SourceKind.ALBUM -> AlbumScanner(this).scan(profile.albumId, profile.includeVideos)
            SourceKind.FOLDER -> SourceScanner(this).scan(
                Uri.parse(profile.sourceTreeUri), profile.includeVideos
            )
        }
        val index = BackupIndex(this, profile.id, IndexScope.of(profile))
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
        val smb = SmbClient(connection)
        val share = smb.resolveShare()
        val onProgress: (Int, Int) -> Unit = { done, total ->
            runOnUiThread {
                if (!isFinishing) binding.tvVerifySummary.text = "正在校验 $done/$total…"
            }
        }
        val report = when (mode) {
            BackupVerify.Mode.FAST -> BackupVerify.fast(
                targets, profile.remoteDir, profile.layout,
                listDir = { dir -> smb.listFileSizes(share, dir) },
                onProgress = onProgress,
            )

            BackupVerify.Mode.FULL -> BackupVerify.full(
                targets, profile.remoteDir, profile.layout,
                read = { path ->
                    try {
                        val digest = smb.digest(share, path)
                        if (digest == null) BackupVerify.ReadBack.Missing
                        else BackupVerify.ReadBack.Ok(digest.size, digest.sha256)
                    } catch (t: Throwable) {
                        BackupVerify.ReadBack.Failed(SmbErrors.describe(t).text)
                    }
                },
                onProgress = onProgress,
            )
        }
        return report.copy(pendingLocal = pendingLocal)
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
                    val index = BackupIndex(this@VerifyActivity, profile.id, IndexScope.of(profile))
                    keys.forEach { index.remove(it) }
                    index.flush()
                    keys.size
                }
            }
            setBusy(false)
            result.onSuccess { removed ->
                LogBus.log("校验备份：已移除 $removed 条异常索引记录，开始补传（不删除远端文件）")
                binding.tvVerifySummary.text = "已移除 $removed 条异常记录并已加入补传；完成后可再次校验确认"
                binding.btnVerifyFix.isEnabled = false
                BackupService.startProfile(this@VerifyActivity, profileId)
                toast("已开始补传 $removed 项（不删除远端文件）")
            }.onFailure { error ->
                val friendly = SmbErrors.describe(error)
                binding.tvVerifySummary.text = "补传准备失败：${friendly.text}"
                LogBus.log("校验备份补传失败：${friendly.text}")
            }
        }
    }

    private fun toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val EXTRA_PROFILE_ID = "profile_id"

        fun intent(context: Context, profileId: String): Intent =
            Intent(context, VerifyActivity::class.java).apply {
                putExtra(EXTRA_PROFILE_ID, profileId)
            }
    }
}
