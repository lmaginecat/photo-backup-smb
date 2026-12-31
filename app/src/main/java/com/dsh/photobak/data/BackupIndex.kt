package com.dsh.photobak.data

import android.content.Context
import com.dsh.photobak.data.codec.IndexCodec
import com.dsh.photobak.data.codec.IndexDocument
import com.dsh.photobak.data.storage.JsonStore
import com.dsh.photobak.data.storage.StoreLocks
import com.dsh.photobak.util.IndexScope
import java.io.File

/**
 * 已备份清单，按配置文件（profile）隔离——不同任务的目标目录不同，
 * 索引必须分开，否则会把已传到 A 目录的文件在 B 目录里误判为"已备份"。
 *
 * v1.7 起从 `Set<String>` 升级为 `Map<String, String>`（索引键 → 上传时计算的
 * SHA-256）：既保持增量判断兼容，又让「校验备份」完整校验、重命名识别与哈希去重
 * 有据可依。旧文件（只有 keys）读取时哈希为空，不清空索引、不触发重传。
 *
 * v2.0：磁盘读写走 [JsonStore] + [IndexCodec]（统一损坏/路径锁/schemaVersion）；
 * 内存 map + `dirty` + 调用方 5s 节流的 `flush()` 语义保持不变（C7 性能项）。
 * 方法级 `@Synchronized` 保护内存 map，文件级由 [StoreLocks] 路径锁跨实例互斥。
 */
class BackupIndex internal constructor(
    private val file: File,
    /** 见 [IndexScope]：源/目标/结构变了，旧清单必须作废。 */
    private val scope: String = "",
    locks: StoreLocks = StoreLocks.default,
    private val log: (String) -> Unit = {},
) {

    constructor(
        context: Context,
        profileId: String,
        scope: String = "",
        log: (String) -> Unit = {},
    ) : this(
        File(
            context.applicationContext.filesDir,
            "backup-index-${profileId.ifBlank { "default" }}.json"
        ),
        scope,
        log = log,
    )

    private val store = JsonStore(file, IndexCodec, locks = locks)
    private val entries = LinkedHashMap<String, String>()
    private var dirty = false

    init {
        load()
    }

    private fun load() {
        if (!file.exists()) return
        // 索引损坏：坏文件已保留为 .corrupt；按"首次备份"重跑是安全方向
        //（最多多传/跳过，不会漏备），但仍要显式记日志，不能静默。
        val document = try {
            store.read()
        } catch (e: CorruptDataException) {
            entries.clear()
            dirty = true
            runCatching {
                log("增量索引损坏，已保留 ${file.name}${AtomicFiles.CORRUPT_SUFFIX}，本轮按首次备份处理")
            }
            return
        } ?: return

        runCatching {
            entries.putAll(document.entries)

            // 源/目标/结构变更后，旧清单不能再约束新一轮，否则会把"没传到新目录"的
            // 文件全判成已备份（用户看到：换了目录，结果是「无新文件」）。
            if (scope.isNotBlank() && IndexScope.needsReset(document.scope, scope)) {
                entries.clear()
                dirty = true
                runCatching {
                    log("任务配置已变更（备份源/目标目录/保存类型），增量清单已重置，本轮按首次备份处理")
                }
            } else if ((document.scope.isBlank() && scope.isNotBlank()) || document.legacy) {
                // 老清单没有签名/没有哈希：接管它，下次 flush 补写，避免升级后全量重传
                dirty = true
            }
            Unit
        }.onFailure {
            runCatching { log("索引读取失败：${it.message}") }
        }
    }

    @Synchronized
    fun contains(key: String): Boolean = entries.containsKey(key)

    /** 该文件上传时记录的 SHA-256；旧索引或未记录时返回 null。 */
    @Synchronized
    fun hashOf(key: String): String? = entries[key]?.takeIf { it.isNotBlank() }

    /**
     * 记录一个已备份文件。[sha256] 非空时一并写入（已有条目也会补上哈希）；
     * 并行上传与串行上传都会调用，因此必须是线程安全的。
     */
    @Synchronized
    fun add(key: String, sha256: String? = null) {
        val existing = entries[key]
        val hash = sha256?.trim().orEmpty()
        if (existing == null) {
            entries[key] = hash
            dirty = true
        } else if (hash.isNotEmpty() && existing != hash) {
            entries[key] = hash
            dirty = true
        }
    }

    /**
     * 摘掉一条记录。远端校验发现文件已不存在时用：
     * 只把"索引里没有"当作需要上传，所以必须先删，否则永远补不回去。
     */
    @Synchronized
    fun remove(key: String) {
        if (entries.remove(key) != null) dirty = true
    }

    /** 当前所有已备份项的键（只读快照）。 */
    @Synchronized
    fun keys(): Set<String> = LinkedHashSet(entries.keys)

    /** 当前全部条目（key -> sha256，无哈希为空串）。 */
    @Synchronized
    fun entries(): Map<String, String> = LinkedHashMap(entries)

    @Synchronized
    fun flush() {
        if (!dirty) return
        store.write(IndexDocument(scope = scope, entries = LinkedHashMap(entries)))
        dirty = false
    }

    @Synchronized
    fun count(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
        dirty = true
        flush()
    }
}
