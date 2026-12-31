package com.dsh.photobak.domain.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 上传前空间预检：能放的放、放不下的留待下次，超大文件不堵住后续小文件。 */
class SpacePlannerTest {

    private val mb = 1024L * 1024L

    @Test
    fun `空间充足时全部接受`() {
        val plan = SpacePlanner.plan(listOf(10 * mb, 20 * mb), freeBytes = 100 * mb, reserveBytes = 10 * mb)
        assertEquals(listOf(0, 1), plan.accepted)
        assertTrue(plan.deferred.isEmpty())
        assertEquals(30 * mb, plan.requiredBytes)
        assertEquals(90 * mb, plan.usableBytes)
    }

    @Test
    fun `超大文件被推迟 后续小文件仍能上传`() {
        val plan = SpacePlanner.plan(
            listOf(60 * mb, 10 * mb, 100 * mb),
            freeBytes = 100 * mb,
            reserveBytes = 20 * mb,
        )
        // usable 80MB：60 放得下（剩 20），10 放得下（剩 10），100 放不下
        assertEquals(listOf(0, 1), plan.accepted)
        assertEquals(listOf(2), plan.deferred)
        assertEquals(70 * mb, plan.requiredBytes)
        assertEquals(100 * mb, plan.deferredBytes)
    }

    @Test
    fun `恰好等于可用空间可以上传`() {
        val plan = SpacePlanner.plan(listOf(80 * mb), freeBytes = 100 * mb, reserveBytes = 20 * mb)
        assertEquals(listOf(0), plan.accepted)
        assertTrue(plan.deferred.isEmpty())
    }

    @Test
    fun `零字节和未知大小不占用空间`() {
        val plan = SpacePlanner.plan(listOf(0L, -1L, 5 * mb), freeBytes = 5 * mb, reserveBytes = 0L)
        assertEquals(listOf(0, 1, 2), plan.accepted)
        assertEquals(5 * mb, plan.requiredBytes)
    }

    @Test
    fun `可用空间为负时全部推迟`() {
        val plan = SpacePlanner.plan(listOf(1L, 0L), freeBytes = 5 * mb, reserveBytes = 10 * mb)
        // 0 字节文件仍允许（不占空间），正大小文件推迟
        assertEquals(listOf(1), plan.accepted)
        assertEquals(listOf(0), plan.deferred)
        assertEquals(0L, plan.usableBytes)
    }

    @Test
    fun `默认预留空间有上下限`() {
        assertEquals(10 * mb, SpacePlanner.defaultReserve(50 * mb))
        assertEquals(10 * mb, SpacePlanner.defaultReserve(100 * mb))
        assertEquals(50 * mb, SpacePlanner.defaultReserve(10_000 * mb))
        assertEquals(0L, SpacePlanner.defaultReserve(0L))
        assertEquals(0L, SpacePlanner.defaultReserve(-5L))
    }
}
