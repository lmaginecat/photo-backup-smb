package com.dsh.photobak.ui

import com.dsh.photobak.appContainer
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.databinding.ActivityRemotePickerBinding
import com.dsh.photobak.databinding.ItemDirEntryBinding
import com.dsh.photobak.smb.RemoteBrowser
import com.dsh.photobak.smb.SmbEntry
import com.dsh.photobak.util.SmbErrors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 远程目录浏览器：逐级进入共享内的子目录，支持新建文件夹，最终把
 * 选中路径（以及可能被自动纠正的共享名）返回给调用方。
 *
 * 如果配置的共享名已失效（部分固件的 sdX# 会随挂载变化），这里会退回到
 * 共享列表让用户重新选，选完顺带把新共享名带回去。
 */
class RemoteDirPickerActivity : AppCompatActivity() {

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs
        get() = appContainer.logs


    private lateinit var binding: ActivityRemotePickerBinding
    private lateinit var connection: SmbConnection
    private var share: String = ""
    private var path: String = ""
    private var showShares = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRemotePickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        connection = SmbConnection(
            host = intent.getStringExtra(EXTRA_HOST).orEmpty(),
            share = intent.getStringExtra(EXTRA_SHARE).orEmpty(),
            user = intent.getStringExtra(EXTRA_USER).orEmpty(),
            password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty(),
            domain = intent.getStringExtra(EXTRA_DOMAIN).orEmpty(),
        )
        share = connection.share.trim('/')
        path = intent.getStringExtra(EXTRA_INITIAL_PATH).orEmpty().trim('/')
        showShares = share.isBlank()

        binding.btnUp.setOnClickListener { goUp() }
        binding.btnNewFolder.setOnClickListener { showNewFolderDialog() }
        binding.btnDeleteFolder.setOnClickListener { confirmDeleteFolder() }
        binding.btnChoose.setOnClickListener { choose() }

        reload()
    }

    private fun reload() {
        binding.tvPath.text = if (showShares) {
            "\\\\${connection.host}（选择共享）"
        } else {
            "\\\\${connection.host}\\$share\\${path.replace('/', '\\')}"
        }
        binding.btnNewFolder.isEnabled = !showShares
        binding.btnDeleteFolder.isEnabled = !showShares && path.isNotBlank()
        binding.llEntries.removeAllViews()
        binding.tvEmpty.visibility = View.GONE
        binding.btnChoose.isEnabled = false

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { loadEntries() }
            }
            binding.btnChoose.isEnabled = !showShares

            result.onSuccess { render(it) }
                .onFailure { error ->
                    logs.log("读取远程目录失败：${SmbErrors.describe(error).withDetail}")
                    binding.tvEmpty.text = "读取失败：${SmbErrors.describe(error).text}"
                    binding.tvEmpty.visibility = View.VISIBLE
                }
        }
    }

    private fun loadEntries(): List<SmbEntry> {
        val browser = RemoteBrowser(connection, logs::log)
        return if (showShares) {
            browser.listShares().map { SmbEntry(it, true) }
        } else {
            browser.listDirs(share, path)
        }
    }

    private fun render(entries: List<SmbEntry>) {
        if (entries.isEmpty()) {
            binding.tvEmpty.text =
                if (showShares) "没有可用的共享" else "此目录下还没有子文件夹"
            binding.tvEmpty.visibility = View.VISIBLE
            return
        }

        entries.forEach { entry ->
            val row = ItemDirEntryBinding.inflate(layoutInflater, binding.llEntries, false)
            row.tvEntryName.text = entry.name
            row.tvEntryMeta.text = if (showShares) "共享" else ""
            row.root.setOnClickListener { onEntryClick(entry) }
            binding.llEntries.addView(row.root)
        }
    }

    private fun onEntryClick(entry: SmbEntry) {
        if (showShares) {
            share = entry.name
            path = ""
            showShares = false
        } else {
            path = if (path.isBlank()) entry.name else "$path/${entry.name}"
        }
        reload()
    }

    private fun goUp() {
        when {
            showShares -> finish()
            path.isBlank() -> {
                showShares = true
                reload()
            }
            else -> {
                path = path.substringBeforeLast('/', "")
                reload()
            }
        }
    }

    private fun showNewFolderDialog() {
        if (showShares) return

        val input = EditText(this).apply {
            hint = "文件夹名称"
            setSingleLine(true)
        }
        val container = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }

        val location = if (path.isBlank()) "共享根目录" else path
        AlertDialog.Builder(this)
            .setTitle("在 $location 下新建文件夹")
            .setView(container)
            .setPositiveButton("创建") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                when {
                    name.isBlank() -> toast("名称不能为空")
                    name.contains('/') || name.contains('\\') -> toast("名称不能包含斜杠")
                    else -> createFolder(name)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun createFolder(name: String) {
        val target = if (path.isBlank()) name else "$path/$name"
        lifecycleScope.launch {
            binding.btnNewFolder.isEnabled = false
            val error = withContext(Dispatchers.IO) {
                runCatching { RemoteBrowser(connection, logs::log).createDir(share, target) }.exceptionOrNull()
            }
            binding.btnNewFolder.isEnabled = true

            if (error == null) {
                logs.log("已创建远程目录：$target")
                toast("已创建 $name")
                path = target
                reload()
            } else {
                logs.log("新建文件夹失败：${SmbErrors.describe(error).withDetail}")
                toast("创建失败：${SmbErrors.describe(error).text}")
            }
        }
    }

    private fun confirmDeleteFolder() {
        if (showShares || path.isBlank()) return
        val target = path
        AlertDialog.Builder(this)
            .setTitle("删除目录")
            .setMessage("确定删除 \\\\${connection.host}\\$share\\${target.replace('/', '\\')} ？\n只能删除空目录，已备份的文件不会被删除。")
            .setPositiveButton("删除") { _, _ -> deleteFolder(target) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteFolder(target: String) {
        lifecycleScope.launch {
            binding.btnDeleteFolder.isEnabled = false
            val error = withContext(Dispatchers.IO) {
                runCatching { RemoteBrowser(connection, logs::log).deleteEmptyDir(share, target) }.exceptionOrNull()
            }
            if (error == null) {
                logs.log("已删除远程目录：$target")
                toast("已删除 $target")
                path = target.substringBeforeLast('/', "")
                reload()
            } else {
                binding.btnDeleteFolder.isEnabled = true
                logs.log("删除目录失败：${SmbErrors.describe(error).withDetail}")
                toast("删除失败：${SmbErrors.describe(error).text}")
            }
        }
    }

    private fun choose() {
        if (showShares) {
            toast("请先进入一个共享")
            return
        }
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(EXTRA_PATH, path)
                .putExtra(EXTRA_SHARE, share)
        )
        finish()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_SHARE = "share"

        private const val EXTRA_HOST = "host"
        private const val EXTRA_USER = "user"
        private const val EXTRA_PASSWORD = "password"
        private const val EXTRA_DOMAIN = "domain"
        private const val EXTRA_INITIAL_PATH = "initial_path"

        fun intent(
            context: Context,
            connection: SmbConnection,
            initialPath: String,
        ): Intent = Intent(context, RemoteDirPickerActivity::class.java).apply {
            putExtra(EXTRA_HOST, connection.host)
            putExtra(EXTRA_SHARE, connection.share)
            putExtra(EXTRA_USER, connection.user)
            putExtra(EXTRA_PASSWORD, connection.password)
            putExtra(EXTRA_DOMAIN, connection.domain)
            putExtra(EXTRA_INITIAL_PATH, initialPath)
        }
    }
}
