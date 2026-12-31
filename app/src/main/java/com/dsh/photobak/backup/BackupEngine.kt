package com.dsh.photobak.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.dsh.photobak.appContainer
import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.BackupStatus
import com.dsh.photobak.data.ConfigStore
import com.dsh.photobak.data.ProfileStore
import com.dsh.photobak.data.SmbConnection
import com.dsh.photobak.engine.BackupRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * 备份核心流程入口，Service 和 Worker 共用。
 *
 * v2 P3 起本类退化为薄外观：持锁（全局串行）、构造 Android 适配端口、把结果映射回
 * 公开类型；流程本身在纯 JVM 的 [BackupRunner]（`engine` 包）里，公开 API 与
 * v1.7.1 完全一致，调用方零改动。
 *
 * 一次执行对应一份 [BackupProfile]：条件检查 → 扫描（相册或目录）→ 索引去重
 * → 逐条上传（含同名策略与重试）→ 落盘索引与逐文件明细 → 写一条历史记录。
 *
 * 单文件失败不中断整批：失败项不进索引，下一轮自动重试；[Outcome.skipped]
 * 单独计数，因为"远端已存在所以没传"和"传失败了"是完全不同的信号。
 */
class BackupEngine {

    /** 全局串行：SMB 连接不适合多任务并发，一次只跑一份配置。 */
    private val mutex = Mutex()

    data class Progress(
        val done: Int,
        val total: Int,
        val name: String,
        val bytesDone: Long = 0L,
        val bytesTotal: Long = 0L,
    ) {
        fun text(): String = buildString {
            append(done)
            append('/')
            append(total)
            if (bytesTotal > 0L) {
                append(" · ")
                append(bytesDone * 100 / bytesTotal)
                append("%")
            }
            append("：")
            append(name)
        }
    }

    data class Outcome(
        val ok: Boolean,
        val message: String,
        val uploaded: Int = 0,
        val failed: Int = 0,
        val skipped: Int = 0,
        val remaining: Int = 0,
        val status: BackupStatus = BackupStatus.SUCCESS,
        /** 本轮被手动停止/暂停中止；服务层不应自动续传下一批。 */
        val aborted: Boolean = false,
        /** 因远端空间不足留待下次的项数；非 0 时不自动续传（空间不会马上变多）。 */
        val deferred: Int = 0,
    )

    /**
     * 执行所有开启了「自动备份」的配置。
     *
     * [checkTriggerConditions] 为 false 时跳过每份任务的 Wi-Fi / 充电条件，
     * 供手动整轮请求使用；自动触发与定时任务保持默认 true。
     * [profileFilter] 可进一步限定本轮参与的任务（如定时窗口只跑启用定时窗口的任务）。
     */
    suspend fun runAuto(
        context: Context,
        trigger: String,
        checkTriggerConditions: Boolean = true,
        profileFilter: ((BackupProfile) -> Boolean)? = null,
        onProgress: ((Progress) -> Unit)? = null,
    ): List<Outcome> {
        val profiles = try {
            ProfileStore(context).autoEnabled().filter { profileFilter == null || profileFilter(it) }
        } catch (t: Throwable) {
            context.appContainer.logs.log("读取任务配置失败（profile.json 可能已损坏）：${t.javaClass.simpleName} ${t.message}")
            return emptyList()
        }
        if (profiles.isEmpty()) {
            context.appContainer.logs.log("没有开启自动备份的任务，跳过")
            return emptyList()
        }
        val connection = ConfigStore(context).loadConnection()
        val run = context.appContainer.run
        val results = ArrayList<Outcome>()
        for (profile in profiles) {
            // 手动「停止」对整个批次生效：一份任务停止后，剩余任务不再启动
            if (run.isStopLatched) break
            val outcome = runProfile(
                context, profile, connection, trigger,
                checkTriggerConditions = checkTriggerConditions,
                onProgress = onProgress,
            )
            results += outcome
            if (outcome.aborted || run.isStopLatched) break
        }
        if (run.isStopLatched && results.size < profiles.size) {
            context.appContainer.logs.log("手动停止：其余 ${profiles.size - results.size} 个任务未执行")
        }
        return results
    }

    /**
     * 执行单份配置。[forceAll] 为真时忽略增量索引，逐个文件按同名策略重新处理。
     * [checkTriggerConditions] 为 false 时忽略任务的 Wi-Fi / 充电条件（手动执行）。
     */
    suspend fun runProfile(
        context: Context,
        profile: BackupProfile,
        connection: SmbConnection,
        trigger: String,
        forceAll: Boolean = false,
        checkTriggerConditions: Boolean = true,
        onProgress: ((Progress) -> Unit)? = null,
    ): Outcome = withContext(Dispatchers.IO) {
        if (!mutex.tryLock()) {
            return@withContext Outcome(false, "已有备份任务在运行", status = BackupStatus.SKIPPED)
        }
        val run = context.appContainer.run
        try {
            val deps = buildAndroidEngineDeps(context, connection)
            val result = BackupRunner(deps).run(
                profile = profile,
                connection = connection,
                trigger = trigger,
                forceAll = forceAll,
                checkTriggerConditions = checkTriggerConditions,
                onProgress = onProgress?.let { callback ->
                    { p: com.dsh.photobak.engine.EngineProgress ->
                        callback(Progress(p.done, p.total, p.name, p.bytesDone, p.bytesTotal))
                    }
                },
            )
            Outcome(
                ok = result.ok,
                message = result.message,
                uploaded = result.uploaded,
                failed = result.failed,
                skipped = result.skipped,
                remaining = result.remaining,
                status = result.status,
                aborted = result.aborted,
                deferred = result.deferred,
            )
        } finally {
            // 兜底：取消/异常路径没有走 finish()，状态不清会让卡片永远停在"备份中"
            run.finish()
            mutex.unlock()
        }
    }

    companion object {
        fun isOnWifi(context: Context): Boolean {
            val manager = context.getSystemService(
                Context.CONNECTIVITY_SERVICE
            ) as? ConnectivityManager ?: return false
            val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }

        fun isCharging(context: Context): Boolean {
            val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                ?: return false
            return manager.isCharging
        }
    }
}
