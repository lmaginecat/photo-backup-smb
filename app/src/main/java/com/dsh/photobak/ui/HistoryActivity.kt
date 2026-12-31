package com.dsh.photobak.ui

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.dsh.photobak.R
import com.dsh.photobak.appContainer
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.HistoryStore
import com.dsh.photobak.databinding.ActivityHistoryBinding
import com.dsh.photobak.databinding.ItemHistoryBinding
import com.dsh.photobak.util.BackupState
import com.dsh.photobak.util.Formats
import com.dsh.photobak.util.HistoryFilter
import com.dsh.photobak.util.HistoryFiltering
import com.dsh.photobak.util.HistoryRefresh
import com.dsh.photobak.util.HistoryRendering
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 备份记录：每次执行一条，包含时间、源目录、目标目录、结果与状态。
 * 执行中的任务也会以「进行中」出现在最上面。
 *
 * 性能：历史可能积累几百条（真机 394 条 / 178KB）。这里做三件事避免主线程卡顿：
 * 1. 读取 + JSON 解析放到 Dispatchers.IO；
 * 2. 卡片视图按 record.id 缓存复用，切 Tab 只 add/remove，不重新 inflate；
 * 3. 首屏只渲染 [HistoryRendering.INITIAL_LIMIT] 条，其余点「加载更多」增量渲染。
 */
class HistoryActivity : AppCompatActivity() {

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs
        get() = appContainer.logs


    /** 容器持有的运行协调器：用于判定 RUNNING 记录是否仍属于当前正在执行的任务。 */
    private val runCtl: RunCoordinator
        get() = appContainer.run

    private lateinit var binding: ActivityHistoryBinding

    /** 当前筛选，旋转屏幕后恢复；默认全部。 */
    private var filter: HistoryFilter = HistoryFilter.ALL

    /** 只在进入页面时读一次；切 Tab 复用，避免反复解析 JSON。 */
    private var cachedRecords: List<BackupRecord> = emptyList()

    /** 最近一次读取是否失败（且没有可展示的旧数据）；空态要显示报错而不是"还没有记录"。 */
    private var loadFailed = false

    /** 每个筛选各自记住「加载更多」翻了几页，切回来不丢位置。 */
    private val pagesByFilter = mutableMapOf<HistoryFilter, Int>()

    /** 已 inflate 的卡片，按 record.id 缓存；绑定内容随数据更新。 */
    private val viewCache = mutableMapOf<String, ItemHistoryBinding>()

    /** 读取任务去重：旋转/快速切 Tab 时只保留最后一次。 */
    private var loadJob: Job? = null

    /** 刷新按钮的加载态（转圈 + 禁用防重复）。 */
    private var refreshItem: MenuItem? = null
    private var refreshing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        if (savedInstanceState != null) {
            filter = runCatching {
                HistoryFilter.valueOf(savedInstanceState.getString(KEY_FILTER, HistoryFilter.ALL.name))
            }.getOrDefault(HistoryFilter.ALL)
            @Suppress("UNCHECKED_CAST")
            (savedInstanceState.getSerializable(KEY_PAGES) as? HashMap<HistoryFilter, Int>)
                ?.let { pagesByFilter.putAll(it) }
        }
        binding.toggleFilter.check(buttonIdFor(filter))

        binding.toggleFilter.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            filter = when (checkedId) {
                R.id.btnFilterSuccess -> HistoryFilter.SUCCESS
                R.id.btnFilterFailed -> HistoryFilter.FAILED
                else -> HistoryFilter.ALL
            }
            // 切 Tab 用缓存，不重新读盘——这是切「全部」卡顿的直接原因
            renderFromCache()
        }

        binding.btnClear.setOnClickListener { confirmClear() }
        binding.btnLoadMore.setOnClickListener {
            pagesByFilter[filter] = (pagesByFilter[filter] ?: 0) + 1
            renderFromCache()
        }
        loadRecords()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.history_menu, menu)
        refreshItem = menu.findItem(R.id.action_refresh)
        // 恢复旋转后可能仍在进行的加载态
        if (refreshing) setRefreshUi(true)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_refresh -> {
            // 防重复点击：正在读取时直接忽略
            if (!refreshing && loadJob?.isActive != true) {
                loadRecords(manual = true)
            }
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_FILTER, filter.name)
        outState.putSerializable(KEY_PAGES, HashMap(pagesByFilter))
        super.onSaveInstanceState(outState)
    }

    private fun buttonIdFor(filter: HistoryFilter): Int = when (filter) {
        HistoryFilter.ALL -> R.id.btnFilterAll
        HistoryFilter.SUCCESS -> R.id.btnFilterSuccess
        HistoryFilter.FAILED -> R.id.btnFilterFailed
    }

    /**
     * 后台读取历史；完成后渲染，并允许后续切 Tab 直接复用。
     *
     * @param manual true=用户点刷新按钮；失败时保留旧列表并 toast，不静默清空。
     */
    private fun loadRecords(manual: Boolean = false) {
        loadJob?.cancel()
        if (manual) setRefreshUi(true)
        showLoading(true)
        loadJob = lifecycleScope.launch {
            val startedAt = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                runCatching { HistoryStore(this@HistoryActivity).list() }
                    .fold(
                        onSuccess = { HistoryRefresh.Result(it, null) },
                        onFailure = { HistoryRefresh.Result(null, it.message) },
                    )
            }
            // 本地读取常常瞬时完成，转圈一闪而过反而像卡顿：给个最小加载时长
            if (manual) {
                delay((MIN_REFRESH_SHOW_MS - (System.currentTimeMillis() - startedAt)).coerceAtLeast(0))
            }
            val applied = HistoryRefresh.apply(cachedRecords, result, manual)
            cachedRecords = applied.records
            loadFailed = applied.failed && cachedRecords.isEmpty()
            showLoading(false)
            if (manual) setRefreshUi(false)
            renderFromCache()
            applied.toast?.let { Toast.makeText(this@HistoryActivity, it, Toast.LENGTH_SHORT).show() }
        }
    }

    /** 刷新按钮的加载态：图标半透明 + 禁用点击（防重复）。 */
    private fun setRefreshUi(loading: Boolean) {
        refreshing = loading
        val item = refreshItem ?: return
        item.isEnabled = !loading
        val icon = ContextCompat.getDrawable(this, R.drawable.ic_refresh)?.mutate()
        icon?.alpha = if (loading) 90 else 255
        item.icon = icon
    }

    private fun showLoading(loading: Boolean) {
        binding.progressHistory.visibility = if (loading) View.VISIBLE else View.GONE
        binding.tvEmpty.visibility = View.GONE
    }

    /**
     * 用缓存渲染列表。视图按 id 复用，新增的记录才 inflate，
     * 切 Tab / 加载更多时不再重复创建几百个 View。
     */
    private fun renderFromCache() {
        val now = System.currentTimeMillis()
        val records = HistoryFiltering.apply(cachedRecords, filter)
        val limit = HistoryRendering.visibleLimit(pagesByFilter[filter] ?: 0)
        val visible = records.take(limit)

        // 先移除不该显示的：保留仍在 visible 里的缓存视图
        val wantedIds = visible.map(HistoryRendering::cacheKey).toSet()
        val iterator = viewCache.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in wantedIds) {
                binding.llHistory.removeView(entry.value.root)
                iterator.remove()
            }
        }

        binding.tvEmpty.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
        if (records.isEmpty()) {
            // 读取失败时不能显示"还没有备份记录"——那会让人以为数据被清空了
            binding.tvEmpty.text = if (loadFailed) {
                "读取备份记录失败：原文件与 .corrupt 副本已保留，未被清空"
            } else {
                HistoryFiltering.emptyText(filter)
            }
        }
        binding.btnClear.isEnabled = cachedRecords.isNotEmpty()

        val hasMore = HistoryRendering.hasMore(records.size, limit)
        binding.btnLoadMore.visibility = if (hasMore) View.VISIBLE else View.GONE
        if (hasMore) {
            binding.btnLoadMore.text = "加载更多（已显示 ${visible.size}/${records.size}）"
        }

        // 按目标顺序 attach：已存在的视图只 moveView，不重建
        visible.forEachIndexed { index, record ->
            val item = viewCache.getOrPut(HistoryRendering.cacheKey(record)) {
                ItemHistoryBinding.inflate(layoutInflater, binding.llHistory, false)
            }
            bindItem(item, record, now)
            if (binding.llHistory.indexOfChild(item.root) != index) {
                binding.llHistory.removeView(item.root)
                binding.llHistory.addView(item.root, index)
            }
        }
    }

    /** 把一条记录绑定到卡片视图。纯绑定，无 IO。 */
    private fun bindItem(item: ItemHistoryBinding, record: BackupRecord, now: Long) {
        item.tvName.text = record.profileName.ifBlank { "未命名任务" }

        // 进程被杀导致的 RUNNING 记录会一直挂着，超过阈值按「已中断」展示
        val interrupted = BackupState.isInterrupted(record, now, liveProfileId = runCtl.live.value?.profileId)
        item.tvStatus.text = if (interrupted) "已中断" else record.status.label
        item.tvStatus.setTextColor(
            if (interrupted) 0xFF757575.toInt() else colorFor(record.status)
        )

        item.tvTime.text = buildString {
            append(Formats.fullDateTime(record.startedAt))
            append(" · 触发：")
            append(record.trigger)
            if (record.durationMs > 0) {
                append(" · 耗时 ")
                append(Formats.duration(record.durationMs))
            }
        }

        item.tvSource.text = "源：${record.sourceLabel.ifBlank { "-" }}"
        item.tvTarget.text = "目标：${record.targetPath.ifBlank { "-" }}"

        item.tvMessage.text = buildString {
            append("成功 ${record.uploaded}")
            append(" · 跳过 ${record.skipped}")
            append(" · 失败 ${record.failed}")
            if (record.deduped > 0) append(" · 去重 ${record.deduped}")
            if (record.remaining > 0) append(" · 剩余 ${record.remaining}")
            if (record.bytes > 0) {
                append(" · ")
                append(Formats.size(record.bytes))
            }
            if (record.fullScan) append(" · 全量")
            if (record.message.isNotBlank()) {
                append("\n")
                append(record.message)
            }
        }

        item.root.setOnClickListener {
            startActivity(FileLogActivity.forBatch(this, record.id))
        }
    }

    private fun colorFor(status: BackupStatus): Int = when (status) {
        BackupStatus.SUCCESS -> 0xFF1F6F5C.toInt()
        BackupStatus.PARTIAL -> 0xFFEF6C00.toInt()
        BackupStatus.FAILED -> 0xFFC62828.toInt()
        BackupStatus.SKIPPED -> 0xFF757575.toInt()
        BackupStatus.RUNNING -> 0xFF1565C0.toInt()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清空记录")
            .setMessage("仅删除本机历史记录，不影响已备份的文件。")
            .setPositiveButton("清空") { _, _ ->
                try {
                    HistoryStore(this).clear()
                } catch (t: Throwable) {
                    // 删除失败时保留界面现状，不能假装已清空
                    logs.log("清空备份记录失败：${t.javaClass.simpleName} ${t.message}")
                    Toast.makeText(this, "清空失败：无法写入存储", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                cachedRecords = emptyList()
                loadFailed = false
                viewCache.values.forEach { binding.llHistory.removeView(it.root) }
                viewCache.clear()
                pagesByFilter.clear()
                Toast.makeText(this, "已清空", Toast.LENGTH_SHORT).show()
                renderFromCache()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private companion object {
        const val KEY_FILTER = "filter"
        const val KEY_PAGES = "pages"
        /** 手动刷新最小加载态时长，避免瞬时完成导致图标闪烁。 */
        const val MIN_REFRESH_SHOW_MS = 350L
    }
}
