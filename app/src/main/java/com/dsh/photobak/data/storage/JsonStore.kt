package com.dsh.photobak.data.storage

import com.dsh.photobak.core.storage.SchemaMigrator
import com.dsh.photobak.data.AtomicFiles
import com.dsh.photobak.data.CorruptDataException
import org.json.JSONObject
import java.io.File

/**
 * 单个 JSON 数据文件的统一读写（P2 J-A 方案：泛型 `JsonStore<T>` + `Codec<T>` + 薄仓库）。
 *
 * 职责边界：
 * - **锁**：按文件路径走 [StoreLocks]（跨实例互斥），`update{}` 把「读 → 改 → 写」变成
 *   锁内不可绕过的原子操作；
 * - **版本**：读路径先过 [SchemaMigrator]（缺 `schemaVersion` 按 1，超前/缺迁移链抛
 *   `SchemaException`，不当作损坏）；写路径统一追加 `schemaVersion`，历史 `version`
 *   字段由 codec 原样保留（v1.7.1 可回退读取）；首次覆盖 v1.7.1 旧文件前先留原样
 *   `<name>.bak`（C3，只留最早一份，失败不阻断写盘）；
 * - **损坏**：文件存在但无法解析 → 先保留 `.corrupt` 副本，再抛 [CorruptDataException]；
 *   怎么处理（失败还是重置）由仓库层决定（R-A），store 不内置策略；
 * - **原子写**：文本走 [AtomicFiles]（`.tmp` + fsync + rename）。
 *
 * 注意：`read()` 在 schema 版本一致时不调用 `migrate()` 的深拷贝（入参 root 是本方法刚
 * 解析出的私有对象，调用方拿不到引用），避免大索引/历史文件每次读取双倍解析成本。
 */
class JsonStore<T>(
    val file: File,
    private val codec: Codec<T>,
    private val schema: SchemaMigrator = SchemaMigrator(1, emptyList()),
    private val locks: StoreLocks = StoreLocks.default,
) {

    /** 文件不存在返回 null；解析/解码失败保留 `.corrupt` 后抛 [CorruptDataException]。 */
    fun read(): T? = locks.withLock(file) { readLocked() }

    /** 原子写入 `codec.encode(value)` 并追加 `schemaVersion`。失败抛 IOException。 */
    fun write(value: T) = locks.withLock(file) { writeLocked(value) }

    /**
     * 锁内 `read → transform → write`。
     * [transform] 返回 null 表示「不写盘」，此时返回当前文档（可能为 null）；
     * 返回非 null 则写盘并返回写入的文档。
     * 读失败（损坏 / schema 异常）时直接抛出，不执行 transform、不写盘。
     */
    fun update(transform: (T?) -> T?): T? = locks.withLock(file) {
        val current = readLocked()
        val next = transform(current)
        if (next == null) {
            current
        } else {
            writeLocked(next)
            next
        }
    }

    /** 在路径锁内执行多步操作（可重入）；需要「读 + 写」原子时由仓库显式使用。 */
    fun <R> locked(block: () -> R): R = locks.withLock(file, block)

    private fun readLocked(): T? {
        if (!file.exists()) return null
        val root = try {
            JSONObject(file.readText())
        } catch (t: Throwable) {
            AtomicFiles.preserveCorrupt(file)
            throw CorruptDataException(file, t)
        }
        // 版本超前/缺迁移链抛 SchemaException：不是文件损坏，不保留 .corrupt、不覆盖
        val migrated = if (schema.versionOf(root) == schema.currentVersion) root else schema.migrate(root)
        return try {
            codec.decode(migrated)
        } catch (t: Throwable) {
            AtomicFiles.preserveCorrupt(file)
            throw CorruptDataException(file, t)
        }
    }

    private fun writeLocked(value: T) {
        backupLegacyOnce()
        val root = codec.encode(value)
        root.put(SchemaMigrator.KEY, schema.currentVersion)
        AtomicFiles.writeText(file, root.toString())
    }

    /**
     * C3 覆盖安装回退保险：首次写回磁盘上的旧版文件（v1.7.1 无 `schemaVersion`，或
     * schema 版本低于当前、需要迁移）前，先留一份原样 `<name>.bak`。
     * `.bak` 已存在则跳过（保留最早那份，幂等）；v2 自己写出的文件不会触发备份。
     */
    private fun backupLegacyOnce() {
        if (!file.exists()) return
        val backup = File(file.parentFile, file.name + AtomicFiles.BACKUP_SUFFIX)
        if (backup.exists()) return
        val legacy = try {
            val root = JSONObject(file.readText())
            !root.has(SchemaMigrator.KEY) || schema.versionOf(root) != schema.currentVersion
        } catch (t: Throwable) {
            true
        }
        if (legacy) AtomicFiles.preserveBackup(file)
    }
}
