package com.dsh.photobak.util

import com.dsh.photobak.data.FileAction
import com.dsh.photobak.data.FileLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileLogRetentionTest {

    private fun log(batchId: String, name: String, at: Long = 0L) = FileLog(
        batchId = batchId,
        profileId = "p",
        name = name,
        remotePath = "\\\\host\\share\\$name",
        size = 1024,
        action = FileAction.UPLOADED,
        message = "",
        at = at,
    )

    @Test
    fun dropsOrphanBatches() {
        val entries = listOf(
            log("keep", "a"),
            log("orphan", "b"),
            log("keep", "c"),
            log("orphan", "d"),
        )
        val result = FileLogRetention.retain(entries, setOf("keep"))
        assertEquals(listOf("a", "c"), result.map { it.name })
    }

    @Test
    fun keepsWholeBatchEvenIfVeryLarge() {
        // 单个批次 4000 条（超过旧的 3000 条上限）必须整批保留，不被腰斩
        val entries = (1..4000).map { log("big", "f$it") }
        val result = FileLogRetention.retain(entries, setOf("big"))
        assertEquals(4000, result.size)
        assertEquals("f1", result.first().name)
        assertEquals("f4000", result.last().name)
    }

    @Test
    fun keepsAllValidBatchesRegardlessOfAge() {
        // 不设批次数上限：120 天窗口内有多少批次就保留多少
        val entries = (1..300).map { log("b$it", "f$it") }
        val result = FileLogRetention.retain(entries, (1..300).map { "b$it" }.toSet())
        assertEquals(300, result.size)
    }

    @Test
    fun emptyValidBatchIdsClearsEverything() {
        val entries = listOf(log("a", "x"), log("b", "y"))
        assertTrue(FileLogRetention.retain(entries, emptySet()).isEmpty())
    }

    @Test
    fun preservesOriginalOrder() {
        val entries = listOf(
            log("b", "1"),
            log("a", "2"),
            log("b", "3"),
        )
        assertEquals(
            listOf("1", "3"),
            FileLogRetention.retain(entries, setOf("b")).map { it.name },
        )
    }
}
