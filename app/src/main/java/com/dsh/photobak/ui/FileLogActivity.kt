package com.dsh.photobak.ui

import com.dsh.photobak.appContainer
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.CorruptDataException
import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.FileLog
import com.dsh.photobak.data.FileLogStore
import com.dsh.photobak.data.HistoryStore
import com.dsh.photobak.databinding.ActivityFileLogBinding
import com.dsh.photobak.databinding.ItemFileLogBinding
import com.dsh.photobak.util.Formats

/**
 * 逐文件上传记录：某个任务最近一次执行的明细，或指定某一批次。
 *
 * 与「备份记录」互补——那边是每次执行的汇总，这边回答"到底哪个文件没上去"。
 * 明细由引擎在批次结束时一次性落盘，所以这里只读。
 */
class FileLogActivity : AppCompatActivity() {

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs
        get() = appContainer.logs


    private lateinit var binding: ActivityFileLogBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFileLogBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        val history = try {
            HistoryStore(this).list()
        } catch (e: CorruptDataException) {
            showError("备份记录读取失败", "历史记录文件已损坏，原文件与 .corrupt 副本均已保留")
            return
        }

        val batchId = resolveBatchId(history)
        if (batchId.isBlank()) {
            binding.tvSubtitle.text = "暂无执行记录"
            binding.tvEmpty.visibility = View.VISIBLE
            return
        }

        val record = history.firstOrNull { it.id == batchId }
        binding.tvSubtitle.text = buildString {
            if (record != null) {
                append(Formats.fullDateTime(record.startedAt))
                append(" · ${record.status.label}")
                append(" · 成功 ${record.uploaded} / 跳过 ${record.skipped} / 失败 ${record.failed}")
                if (record.deduped > 0) append(" / 去重 ${record.deduped}")
            } else {
                append("批次 $batchId")
            }
        }

        val logs = try {
            FileLogStore(this, logs::log).forBatch(batchId)
        } catch (e: CorruptDataException) {
            showError("逐文件明细读取失败", "明细文件已损坏，原文件与 .corrupt 副本均已保留")
            return
        }
        render(logs)
    }

    /** 读取失败时明确展示原因，不能落到「暂无明细」让人以为没有记录。 */
    private fun showError(title: String, detail: String) {
        logs.log("$title：$detail")
        binding.tvSubtitle.text = title
        binding.llLogs.removeAllViews()
        binding.tvEmpty.visibility = View.VISIBLE
        binding.tvEmpty.text = detail
    }

    /** 允许直接传批次 id；只传任务 id 时取该任务最近一次执行。 */
    private fun resolveBatchId(history: List<BackupRecord>): String {
        val batchId = intent.getStringExtra(EXTRA_BATCH_ID).orEmpty()
        if (batchId.isNotBlank()) return batchId

        val profileId = intent.getStringExtra(EXTRA_PROFILE_ID).orEmpty()
        if (profileId.isBlank()) return ""
        return history.firstOrNull { it.profileId == profileId }?.id.orEmpty()
    }

    private fun render(logs: List<FileLog>) {
        binding.llLogs.removeAllViews()
        binding.tvEmpty.visibility = if (logs.isEmpty()) View.VISIBLE else View.GONE

        logs.forEach { log ->
            val item = ItemFileLogBinding.inflate(layoutInflater, binding.llLogs, false)
            item.tvFileName.text = log.name
            item.tvAction.text = log.action.label
            item.tvAction.setTextColor(colorFor(log.action))
            item.tvRemotePath.text = log.remotePath.ifBlank { "-" }

            item.tvMessage.text = buildString {
                append(Formats.size(log.size))
                if (log.message.isNotBlank()) {
                    append(" · ")
                    append(log.message)
                }
            }
            binding.llLogs.addView(item.root)
        }
    }

    private fun colorFor(action: FileAction): Int = when (action) {
        FileAction.UPLOADED -> 0xFF1F6F5C.toInt()
        FileAction.SKIPPED -> 0xFF757575.toInt()
        FileAction.FAILED -> 0xFFC62828.toInt()
        // 去重是"清理"而不是"报错"，用橙色区分于失败
        FileAction.DEDUP -> 0xFFEF6C00.toInt()
        // 空间不足待下次：非失败但需要用户关注（清理服务器空间）
        FileAction.DEFERRED -> 0xFFEF6C00.toInt()
    }

    companion object {
        private const val EXTRA_BATCH_ID = "batch_id"
        private const val EXTRA_PROFILE_ID = "profile_id"

        /** 查看某个任务最近一次执行的文件明细。 */
        fun forProfile(context: Context, profileId: String): Intent =
            Intent(context, FileLogActivity::class.java)
                .putExtra(EXTRA_PROFILE_ID, profileId)

        /** 查看指定批次的文件明细。 */
        fun forBatch(context: Context, batchId: String): Intent =
            Intent(context, FileLogActivity::class.java)
                .putExtra(EXTRA_BATCH_ID, batchId)
    }
}
