package com.dsh.photobak.data.storage

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 路径键控的进程级锁表（P2 L-A 过渡方案）。
 *
 * 同一个数据文件可能被多个 Store 实例同时读写（后台引擎、首页、编辑页、校验页各自
 * `new ProfileStore(context)`），方法上的实例锁挡不住跨实例的「读 → 改 → 写」交错。
 * 这里以规范化绝对路径为键共享一把锁，让所有实例对同一文件的临界区互斥。
 *
 * 说明：这是基础设施级的有界映射（键 = 数据文件路径，数量有界），不是业务状态；
 * P4 把 Store 收口为容器单实例后，可移除 [default] 并改为纯注入。
 */
class StoreLocks {

    private val locks = ConcurrentHashMap<String, Any>()

    /** 取（必要时创建）[file] 对应的锁对象；同一规范化路径永远返回同一个对象。 */
    fun lockFor(file: File): Any = locks.computeIfAbsent(keyOf(file)) { Any() }

    /** 在 [file] 的路径锁内执行 [block]（可重入）。 */
    fun <R> withLock(file: File, block: () -> R): R = synchronized(lockFor(file), block)

    private fun keyOf(file: File): String =
        runCatching { file.canonicalPath }
            .getOrElse { file.absoluteFile.normalize().path }

    companion object {
        /** 进程级默认锁表（L-A：过渡期全局共享，P4 收口到容器后可移除）。 */
        val default: StoreLocks = StoreLocks()
    }
}
