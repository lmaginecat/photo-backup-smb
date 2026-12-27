package com.dsh.photobak.util

import com.dsh.photobak.data.BackupProfile
import com.dsh.photobak.data.ConflictPolicy
import com.dsh.photobak.data.Layout
import com.dsh.photobak.data.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 执行期间编辑任务，增量清单必须跟着"作用域"一起失效。
 *
 * 真实场景：任务正在往 `PhotoBackup/Camera` 跑，用户趁这段时间把目标目录
 * 改成 `Photo/New`。本轮按开始时的快照继续写老目录（不中断），但下一轮如果还用
 * 旧清单判定，就会把所有文件当成"已备份"，新目录里一个文件都没有还显示"无新文件"。
 */
class IndexScopeTest {

    private fun album(id: Long = 111L, dir: String = "Camera") = BackupProfile(
        id = "p1",
        name = "相机",
        sourceKind = SourceKind.ALBUM,
        albumId = id,
        albumName = "Camera",
        remoteDir = dir,
    )

    @Test
    fun `换相册会改变作用域`() {
        assertTrue(IndexScope.of(album(id = 111L)) != IndexScope.of(album(id = 222L)))
    }

    @Test
    fun `换目标目录或保存类型会改变作用域`() {
        val base = album()
        assertTrue(IndexScope.of(base) != IndexScope.of(base.copy(remoteDir = "Photo/New")))
        assertTrue(IndexScope.of(base) != IndexScope.of(base.copy(layout = Layout.YEAR_MONTH)))
    }

    @Test
    fun `只有名称 同名策略 去重 上限变化时作用域不变`() {
        val base = album()
        val edited = base.copy(
            name = "改个名字",
            conflict = ConflictPolicy.OVERWRITE,
            dedup = true,
            maxPerRun = 10,
            retryCount = 0,
        )
        assertEquals(IndexScope.of(base), IndexScope.of(edited))
    }

    @Test
    fun `老清单没有签名时按接管处理 不作废`() {
        // 升级路径：1.4.0 的清单没有 scope 字段，若当成"变更"就会整库重传
        assertFalse(IndexScope.needsReset(null, "ALBUM|111|Camera|FLAT"))
        assertFalse(IndexScope.needsReset("", "ALBUM|111|Camera|FLAT"))
        assertFalse(IndexScope.needsReset("   ", "ALBUM|111|Camera|FLAT"))
    }

    @Test
    fun `签名不同才作废清单`() {
        assertTrue(IndexScope.needsReset("ALBUM|111|Camera|FLAT", "ALBUM|111|Photo/New|FLAT"))
        assertFalse(IndexScope.needsReset("ALBUM|111|Camera|FLAT", "ALBUM|111|Camera|FLAT"))
    }

    @Test
    fun `执行期间改名或改目标 会被识别为配置已修改`() {
        val before = album()
        assertTrue(IndexScope.executionChanged(before, before.copy(name = "新名字")))
        assertTrue(IndexScope.executionChanged(before, before.copy(remoteDir = "Other")))
        assertTrue(IndexScope.executionChanged(before, before.copy(dedup = true)))
        assertTrue(IndexScope.executionChanged(before, before.copy(includeVideos = true)))
    }

    @Test
    fun `只切自动备份开关不算修改配置`() {
        val before = album()
        // 这两个开关只决定"下次要不要跑"，不影响本轮行为，不该在日志里报"配置已修改"
        assertFalse(
            IndexScope.executionChanged(
                before,
                before.copy(autoEnabled = !before.autoEnabled, autoOnOpen = !before.autoOnOpen),
            )
        )
    }
}
