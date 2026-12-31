package com.dsh.photobak.data.storage

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** L-A 路径键控进程级锁表：同文件同锁、跨实例互斥、可重入。 */
class StoreLocksTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "photobak-locks-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun `同一文件的不同路径写法映射到同一把锁`() {
        val locks = StoreLocks()
        val a = File(dir, "a.json")
        a.writeText("{}")
        val sameViaDot = File(dir, "./a.json")
        assertSame(locks.lockFor(a), locks.lockFor(sameViaDot))
    }

    @Test
    fun `不同文件映射到不同锁`() {
        val locks = StoreLocks()
        assertNotSame(locks.lockFor(File(dir, "a.json")), locks.lockFor(File(dir, "b.json")))
    }

    @Test
    fun `不同 StoreLocks 实例各自独立`() {
        val file = File(dir, "a.json")
        assertNotSame(StoreLocks().lockFor(file), StoreLocks().lockFor(file))
    }

    @Test
    fun `default 是进程共享的同一锁表`() {
        val file = File(dir, "a.json")
        assertSame(StoreLocks.default, StoreLocks.default)
        assertSame(StoreLocks.default.lockFor(file), StoreLocks.default.lockFor(file))
    }

    @Test
    fun `withLock 保证并发互斥 不丢计数`() {
        val locks = StoreLocks()
        val file = File(dir, "counter.json")
        var counter = 0
        val threads = 2
        val perThread = 300
        val errors = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(1)
        val workers = (0 until threads).map {
            Thread {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(perThread) {
                        locks.withLock(file) {
                            val current = counter
                            Thread.yield()
                            counter = current + 1
                        }
                    }
                } catch (t: Throwable) {
                    errors.compareAndSet(null, t)
                }
            }.also { it.start() }
        }
        start.countDown()
        workers.forEach { it.join(30_000) }
        errors.get()?.let { throw it }
        assertEquals(threads * perThread, counter)
    }

    @Test
    fun `withLock 同线程可重入并返回结果`() {
        val locks = StoreLocks()
        val file = File(dir, "a.json")
        val value = locks.withLock(file) {
            locks.withLock(file) { 42 }
        }
        assertEquals(42, value)
    }
}
