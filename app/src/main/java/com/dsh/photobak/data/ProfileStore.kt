package com.dsh.photobak.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 备份配置文件的持久化（profiles.json）。
 * 数量很小（个位数到十几个），每次读写整个文件即可，不引入数据库。
 *
 * 锁必须是**进程级**的：编辑页、首页卡片开关、后台服务各自 `new ProfileStore`，
 * 方法上的 `@Synchronized` 只锁住各自实例，挡不住"服务读 → 用户保存 → 服务写回"
 * 这种交错的读改写。执行期间允许编辑，正是最容易撞上它的场景。
 *
 * 写盘走 [AtomicFiles]：半截文件视为损坏（[CorruptDataException]）而不是"没有任务"，
 * 且损坏后拒绝覆盖写，避免一次坏读把全部任务配置抹掉。
 */
class ProfileStore internal constructor(private val file: File) {

    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, "profiles.json")
    )

    fun list(): List<BackupProfile> = synchronized(LOCK) { read() }

    fun find(id: String): BackupProfile? = synchronized(LOCK) {
        read().firstOrNull { it.id == id }
    }

    /** 存在则覆盖，不存在则追加。 */
    fun save(profile: BackupProfile) = synchronized(LOCK) {
        val all = read().toMutableList()
        val index = all.indexOfFirst { it.id == profile.id }
        if (index >= 0) all[index] = profile else all.add(profile)
        write(all)
    }

    fun delete(id: String) = synchronized(LOCK) {
        write(read().filterNot { it.id == id })
    }

    fun setAutoEnabled(id: String, enabled: Boolean) = synchronized(LOCK) {
        val all = read().toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized
        all[index] = all[index].copy(autoEnabled = enabled)
        write(all)
    }

    fun autoEnabled(): List<BackupProfile> = synchronized(LOCK) {
        read().filter { it.autoEnabled }
    }

    private fun read(): List<BackupProfile> =
        AtomicFiles.readJson(file) { text ->
            val root = JSONObject(text)
            val array = root.optJSONArray("profiles") ?: JSONArray()
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { BackupProfile.fromJson(it) }
            }
        } ?: emptyList()

    private fun write(profiles: List<BackupProfile>) {
        val array = JSONArray()
        profiles.forEach { array.put(it.toJson()) }
        AtomicFiles.writeText(file, JSONObject().put("version", 1).put("profiles", array).toString())
    }

    private companion object {
        /** 所有实例共享，保证跨页面的读改写原子。 */
        val LOCK = Any()
    }
}
