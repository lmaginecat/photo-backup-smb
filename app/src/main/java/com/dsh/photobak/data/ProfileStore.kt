package com.dsh.photobak.data

import android.content.Context
import com.dsh.photobak.data.codec.ProfileListCodec
import com.dsh.photobak.data.storage.JsonStore
import com.dsh.photobak.data.storage.StoreLocks
import java.io.File

/**
 * 备份配置文件的持久化（profiles.json）。
 * 数量很小（个位数到十几个），每次读写整个文件即可，不引入数据库。
 *
 * 锁必须是**进程级**的：编辑页、首页卡片开关、后台服务各自 `new ProfileStore`，
 * 方法上的 `@Synchronized` 只锁住各自实例，挡不住"服务读 → 用户保存 → 服务写回"
 * 这种交错的读改写。执行期间允许编辑，正是最容易撞上它的场景。
 * v2.0：读写/路径锁/损坏处理统一走 [JsonStore]（锁按文件路径跨实例互斥），
 * 公开 API 与 v1.7.1 一致。
 *
 * 写盘走 [AtomicFiles]：半截文件视为损坏（[CorruptDataException]）而不是"没有任务"，
 * 且损坏后拒绝覆盖写，避免一次坏读把全部任务配置抹掉。
 */
class ProfileStore internal constructor(
    file: File,
    locks: StoreLocks = StoreLocks.default,
) {

    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, "profiles.json")
    )

    private val store = JsonStore(file, ProfileListCodec, locks = locks)

    fun list(): List<BackupProfile> = store.read() ?: emptyList()

    fun find(id: String): BackupProfile? = list().firstOrNull { it.id == id }

    /** 存在则覆盖，不存在则追加。 */
    fun save(profile: BackupProfile) {
        store.update { current ->
            val all = (current ?: emptyList()).toMutableList()
            val index = all.indexOfFirst { it.id == profile.id }
            if (index >= 0) all[index] = profile else all.add(profile)
            all
        }
    }

    fun delete(id: String) {
        store.update { current ->
            (current ?: emptyList()).filterNot { p -> p.id == id }
        }
    }

    fun setAutoEnabled(id: String, enabled: Boolean) {
        store.update { current ->
            val all = (current ?: emptyList()).toMutableList()
            val index = all.indexOfFirst { it.id == id }
            if (index < 0) {
                null // 找不到：不写盘
            } else {
                all[index] = all[index].copy(autoEnabled = enabled)
                all
            }
        }
    }

    fun autoEnabled(): List<BackupProfile> = list().filter { it.autoEnabled }
}
