package com.dsh.photobak.core

import com.dsh.photobak.core.event.FinishedSignal
import com.dsh.photobak.core.log.LogStore
import com.dsh.photobak.core.state.PauseController
import com.dsh.photobak.core.state.RunCoordinator
import com.dsh.photobak.core.state.RunStateStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * v2 的依赖容器（手写构造注入，不引入 DI 框架）。
 *
 * 目标：所有跨组件共享的状态与能力都从这里取，不再经由进程级 `object` 单例；
 * 单测可直接 `AppContainer(clock = fakeClock)` 构造独立实例。
 * 随着 P1/P3/P4 推进，Store / SMB 网关 / 调度器会陆续挂到这里。
 *
 * @param logSink 日志外送口（生产接 `android.util.Log.i("PhotoBak", …)`；纯 JVM 单测默认不接）。
 */
class AppContainer(
    val clock: () -> Long = { System.currentTimeMillis() },
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    logSink: (String) -> Unit = {},
) {
    /** 运行协调器：实时状态（[RunStateStore]）+ 暂停/停止控制（[PauseController]）+ 停止闩锁。 */
    val run: RunCoordinator = RunCoordinator(clock)

    /** 进程内日志总线（只留最近 500 行），替代 v1 `util.LogBus`。 */
    val logs: LogStore = LogStore(clock, logSink)

    /** 备份完成信号，替代 v1 `util.BackupEvents`。 */
    val finished: FinishedSignal = FinishedSignal(clock)

    val runState: RunStateStore get() = run.states

    val pause: PauseController get() = run.gate
}
