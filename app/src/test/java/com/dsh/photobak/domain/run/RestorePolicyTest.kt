package com.dsh.photobak.domain.run

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 恢复任务动作决策：核心是「周期检查只保活、不触发备份」，
 * 只有真实的网络重连（triggerBackup=true）才拉起并跑一轮。
 */
class RestorePolicyTest {

    @Test
    fun `开关关闭时一律不动`() {
        assertEquals(
            RestorePolicy.Action.NONE,
            RestorePolicy.action(serviceEnabled = false, reachable = true, serviceAlive = false, triggerBackup = true),
        )
        assertEquals(
            RestorePolicy.Action.NONE,
            RestorePolicy.action(serviceEnabled = false, reachable = false, serviceAlive = true, triggerBackup = false),
        )
    }

    @Test
    fun `服务器不可达时停掉后台服务`() {
        assertEquals(
            RestorePolicy.Action.STOP,
            RestorePolicy.action(serviceEnabled = true, reachable = false, serviceAlive = true, triggerBackup = false),
        )
        assertEquals(
            RestorePolicy.Action.STOP,
            RestorePolicy.action(serviceEnabled = true, reachable = false, serviceAlive = false, triggerBackup = true),
        )
    }

    @Test
    fun `周期检查且服务活着时什么都不做`() {
        // 关键回归：以前这里会触发一整轮自动备份并写历史，导致 7202 条空轮次记录
        assertEquals(
            RestorePolicy.Action.NONE,
            RestorePolicy.action(serviceEnabled = true, reachable = true, serviceAlive = true, triggerBackup = false),
        )
    }

    @Test
    fun `周期检查且服务不在时只保活不跑备份`() {
        assertEquals(
            RestorePolicy.Action.START_KEEPALIVE,
            RestorePolicy.action(serviceEnabled = true, reachable = true, serviceAlive = false, triggerBackup = false),
        )
    }

    @Test
    fun `真实重连边沿才拉起并执行一轮`() {
        assertEquals(
            RestorePolicy.Action.START_AND_RUN,
            RestorePolicy.action(serviceEnabled = true, reachable = true, serviceAlive = false, triggerBackup = true),
        )
        // 服务虽在，但这是一次真实的断网重连：仍应跑一轮补上断网期间的新文件
        assertEquals(
            RestorePolicy.Action.START_AND_RUN,
            RestorePolicy.action(serviceEnabled = true, reachable = true, serviceAlive = true, triggerBackup = true),
        )
    }
}
