package com.dsh.photobak.ui

import com.dsh.photobak.appContainer
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.dsh.photobak.data.Album
import com.dsh.photobak.data.BackupIndex
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SourceKind
import com.dsh.photobak.databinding.ActivityAlbumPickerBinding
import com.dsh.photobak.databinding.ItemAlbumBinding
import com.dsh.photobak.scan.AlbumScanner
import com.dsh.photobak.domain.album.AlbumProgress
import com.dsh.photobak.util.IndexScope
import com.dsh.photobak.util.Thumbnails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 系统相册选择器（MediaStore bucket 网格）。
 *
 * 相比让用户走系统目录选择器逐级点进 DCIM/Camera，这里直接把"有哪些相册、
 * 各有多少张"摆出来，一步选定——这是相册备份场景最省心的入口。
 *
 * 读取媒体库需要 READ_MEDIA_IMAGES（Android 13+）或 READ_EXTERNAL_STORAGE，
 * 属运行时权限：拒绝时不做静默失败，明确提示可以改用「选择目录」。
 */
class AlbumPickerActivity : AppCompatActivity() {

    /** 容器持有的日志总线，替代 v1 的 LogBus 全局 object。 */
    private val logs
        get() = appContainer.logs


    private lateinit var binding: ActivityAlbumPickerBinding
    private var includeVideos = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.any { it } || hasImagePermission()) {
            load()
        } else {
            showPermissionHint()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAlbumPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        includeVideos = intent.getBooleanExtra(EXTRA_INCLUDE_VIDEOS, false)
        binding.tvHint.text = if (includeVideos) {
            "相册来自系统媒体库，点选即可作为备份源（含视频）"
        } else {
            "相册来自系统媒体库，点选即可作为备份源（当前任务只备份图片）"
        }

        if (hasImagePermission()) {
            load()
        } else {
            permissionLauncher.launch(mediaPermissions())
        }
    }

    private fun hasImagePermission(): Boolean = ContextCompat.checkSelfPermission(
        this, mediaPermissions().first()
    ) == PackageManager.PERMISSION_GRANTED

    private fun mediaPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun showPermissionHint() {
        binding.pbLoading.visibility = View.GONE
        binding.tvEmpty.text = "没有相册读取权限。\n可以点这里重新授权，或在任务里改用「选择目录」"
        binding.tvEmpty.visibility = View.VISIBLE
        binding.tvEmpty.setOnClickListener {
            // 用户勾了「不再询问」时再请求不会弹窗，只能把他带到系统设置页
            val canAsk = mediaPermissions().any { shouldShowRequestPermissionRationale(it) }
            if (canAsk) {
                permissionLauncher.launch(mediaPermissions())
            } else {
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
                Toast.makeText(this, "请在系统设置里允许读取照片和视频", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun load() {
        binding.pbLoading.visibility = View.VISIBLE
        binding.tvEmpty.visibility = View.GONE

        lifecycleScope.launch {
            // 统计始终包含图片和视频：相册预览要反映相册真实内容，
            // 任务是否备份视频由 ProfileActivity 的开关决定，不在这里裁剪。
            val result = withContext(Dispatchers.IO) {
                runCatching { AlbumScanner(this@AlbumPickerActivity, logs::log).listAlbums() }
            }
            binding.pbLoading.visibility = View.GONE

            result.onSuccess { albums ->
                if (albums.isEmpty()) {
                    binding.tvEmpty.text = "没有找到相册"
                    binding.tvEmpty.visibility = View.VISIBLE
                } else {
                    binding.pbLoading.visibility = View.VISIBLE
                    val progress = withContext(Dispatchers.IO) {
                        runCatching { computeProgress(albums) }.getOrElse { emptyMap() }
                    }
                    binding.pbLoading.visibility = View.GONE
                    render(albums, progress)
                }
            }.onFailure { error ->
                logs.log("读取相册失败：${error.javaClass.simpleName} ${error.message}")
                binding.tvEmpty.text = when (error) {
                    is SecurityException -> "没有相册读取权限，请重新授权"
                    else -> "读取相册失败：${error.message ?: error.javaClass.simpleName}"
                }
                binding.tvEmpty.visibility = View.VISIBLE
            }
        }
    }

    /**
     * 已备份进度：对该相册所有任务（同一 bucketId）的索引取并集，与本相册媒体键比对。
     * 统计包含图片+视频（与相册总数口径一致），键里没有的视频/文件自然不计入已备份。
     *
     * 性能：每个任务索引只读一次；全部相册的媒体键由 [AlbumScanner.indexKeysByBucket]
     * 一次全库遍历给出（旧实现是「相册数 × 任务数」次索引 JSON 重读 + 「相册数 × 2」次
     * MediaStore 查询，相册多时打开选择器会卡好几秒）。
     */
    private fun computeProgress(albums: List<Album>): Map<Long, AlbumProgress.Result> {
        val profiles = runCatching { ProfileStore(this).list() }.getOrNull().orEmpty()
            .filter { it.sourceKind == SourceKind.ALBUM && it.albumId != 0L }
        if (profiles.isEmpty()) return emptyMap()
        val byAlbum = profiles.groupBy { it.albumId }
        val keysByProfile = HashMap<String, Set<String>>()
        for (p in profiles) {
            keysByProfile[p.id] = runCatching {
                BackupIndex(this, p.id, IndexScope.of(p), logs::log).keys()
            }.getOrDefault(emptySet())
        }
        val scanned = runCatching { AlbumScanner(this, logs::log).indexKeysByBucket() }.getOrElse { emptyMap() }
        val out = HashMap<Long, AlbumProgress.Result>()
        for (album in albums) {
            val list = byAlbum[album.bucketId] ?: continue
            val backedUp = HashSet<String>()
            for (p in list) backedUp += keysByProfile[p.id].orEmpty()
            val keys = scanned[album.bucketId].orEmpty()
            out[album.bucketId] = AlbumProgress.compute(album.count, keys, backedUp)
        }
        return out
    }

    private fun render(albums: List<Album>, progress: Map<Long, AlbumProgress.Result>) {
        binding.gridAlbums.removeAllViews()

        albums.forEach { album ->
            val card = ItemAlbumBinding.inflate(layoutInflater, binding.gridAlbums, false)
            card.tvAlbumName.text = album.name
            card.tvAlbumMeta.text = album.metaText
            val p = progress[album.bucketId]
            if (p != null) {
                card.tvAlbumProgress.visibility = View.VISIBLE
                card.tvAlbumProgress.text = p.text()
                val badge = p.badge()
                card.tvAlbumBadge.visibility = if (badge.isBlank()) View.GONE else View.VISIBLE
                card.tvAlbumBadge.text = badge
            } else {
                card.tvAlbumProgress.visibility = View.GONE
                card.tvAlbumBadge.visibility = View.GONE
            }
            card.root.setOnClickListener { choose(album) }
            binding.gridAlbums.addView(card.root)

            val cover = album.coverUri ?: return@forEach
            lifecycleScope.launch {
                val bitmap = withContext(Dispatchers.IO) {
                    runCatching { Thumbnails.load(this@AlbumPickerActivity, cover, 320) }.getOrNull()
                }
                if (bitmap != null && !isFinishing) card.ivCover.setImageBitmap(bitmap)
            }
        }
    }

    private fun choose(album: Album) {
        if (album.count == 0) {
            Toast.makeText(this, "这个相册是空的", Toast.LENGTH_SHORT).show()
            return
        }
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(EXTRA_ALBUM_ID, album.bucketId)
                .putExtra(EXTRA_ALBUM_NAME, album.name)
                .putExtra(EXTRA_ALBUM_COUNT, album.count)
        )
        finish()
    }

    companion object {
        const val EXTRA_ALBUM_ID = "album_id"
        const val EXTRA_ALBUM_NAME = "album_name"
        const val EXTRA_ALBUM_COUNT = "album_count"
        private const val EXTRA_INCLUDE_VIDEOS = "include_videos"

        fun intent(context: Context, includeVideos: Boolean): Intent =
            Intent(context, AlbumPickerActivity::class.java).apply {
                putExtra(EXTRA_INCLUDE_VIDEOS, includeVideos)
            }
    }
}
