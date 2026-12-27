package com.dsh.photobak.backup

/**
 * 手动暂停闸门：执行线程在检查点阻塞，直到用户点「继续」或被中止（服务停止）。
 *
 * 纯 JVM 实现，不依赖 Android，可直接单测。之所以做成阻塞等待而不是轮询休眠：
 * - 暂停响应要快：上传循环每 128 KB 一个检查点，点暂停后最多写完当前这一块就停；
 * - 恢复要立刻继续，不能靠 1 秒轮询带来的延迟；
 * - 暂停期间不能空转 CPU，也不应该继续写盘/占网络。
 *
 * 线程安全：`paused` / `aborted` 用 volatile 提供无锁快路径（未暂停时检查点几乎零开销），
 * 状态切换与等待都在同一把锁里完成，避免「刚设置暂停、检查点恰好错过」的竞态。
 */
class PauseGate {

    private val lock = Object()

    @Volatile
    private var paused = false

    @Volatile
    private var aborted = false

    val isPaused: Boolean
        get() = paused

    /** 新一轮执行开始前复位：清掉上一轮可能残留的暂停/中止标记。 */
    fun reset() {
        synchronized(lock) {
            paused = false
            aborted = false
        }
    }

    /** 暂停。返回 true 表示确实从运行切到了暂停；已暂停或已中止时返回 false。 */
    fun pause(): Boolean {
        synchronized(lock) {
            if (aborted || paused) return false
            paused = true
            return true
        }
    }

    /** 继续。返回 true 表示确实从暂停恢复并唤醒了等待中的执行线程。 */
    fun resume(): Boolean {
        synchronized(lock) {
            if (!paused) return false
            paused = false
            lock.notifyAll()
            return true
        }
    }

    /**
     * 中止当前暂停（仅当确实处于暂停中）：唤醒等待者并让它沿调用链退出。
     * 返回 true 表示确有暂停中的执行被中止。未暂停时不产生任何影响，
     * 因此不会改变「服务停止时普通运行继续跑完」的既有行为。
     */
    fun abort(): Boolean {
        synchronized(lock) {
            if (!paused) return false
            paused = false
            aborted = true
            lock.notifyAll()
            return true
        }
    }

    /**
     * 手动「停止」当前轮：无论是否处于暂停，都唤醒等待者并让检查点抛出中止。
     * 与 [abort] 的区别是未暂停时也生效；返回 true 表示这次确实从"未中止"切到了"中止"。
     * 已上传的部分保留，未处理文件留待下次。
     */
    fun stop(): Boolean {
        synchronized(lock) {
            if (aborted) return false
            paused = false
            aborted = true
            lock.notifyAll()
            return true
        }
    }

    /**
     * 检查点：未暂停时立即返回 true；暂停时阻塞到「继续」（true）或「被中止」（false）。
     * 线程被中断同样按中止处理并保留中断标记。
     */
    fun awaitResume(): Boolean {
        if (!paused && !aborted) return true
        synchronized(lock) {
            while (paused && !aborted) {
                try {
                    lock.wait()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return !aborted
        }
    }
}

/**
 * 暂停等待被中止（暂停期间后台服务停止等）。
 *
 * 沿 `SmbClient.upload` → `BackupEngine` 的调用链向上抛：上传会先清理本次临时文件，
 * 重试逻辑不会把它当成网络错误重试，引擎保留已上传计数并按「已停止」收尾。
 */
class PauseAbortedException : RuntimeException("已暂停的备份被中止")
