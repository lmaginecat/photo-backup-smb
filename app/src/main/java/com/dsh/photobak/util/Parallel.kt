package com.dsh.photobak.util

import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 小型并行 map（纯 JVM）。
 *
 * 用于 IO 密集型、彼此独立的远端操作：列目录、读回校验。SMB 每次请求都要等
 * 一个网络往返，串行做 N 个目录 = N 个往返；并行 4 路后总耗时约等于最慢一路。
 * 远端带宽不是瓶颈时（小目录列表、小文件读回）提升接近线性；大文件读回会
 * 共享带宽，故并行度保持克制（默认 4）。
 */
object Parallel {

    /** 保持输入顺序返回结果。任一任务抛异常会在收集结果时重新抛出（调用方自行 runCatching）。 */
    fun <T, R> map(items: List<T>, threads: Int = 4, worker: (T) -> R): List<R> {
        if (items.size <= 1 || threads <= 1) return items.map(worker)
        val n = minOf(threads, items.size)
        val pool = Executors.newFixedThreadPool(n) { r ->
            Thread(r, "photobak-io").apply { isDaemon = true }
        }
        try {
            val futures = items.map { item -> pool.submit(Callable { worker(item) }) }
            return futures.map { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
