package com.dsh.photobak.core.event

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EventBusTest {

    @Test
    fun `订阅后收到事件`() = runBlocking {
        val bus = EventBus<String>()
        val got = CompletableDeferred<String>()
        val job = launch(Dispatchers.Default) {
            got.complete(withTimeout(2_000) { bus.events.first() })
        }
        delay(100)
        assertTrue(bus.emit("saved"))
        assertEquals("saved", withTimeout(2_000) { got.await() })
        job.join()
    }

    @Test
    fun `多个订阅者都能收到同一事件`() = runBlocking {
        val bus = EventBus<String>()
        val a = CompletableDeferred<String>()
        val b = CompletableDeferred<String>()
        val ja = launch(Dispatchers.Default) { a.complete(withTimeout(2_000) { bus.events.first() }) }
        val jb = launch(Dispatchers.Default) { b.complete(withTimeout(2_000) { bus.events.first() }) }
        delay(100)
        bus.emit("done")
        assertEquals("done", withTimeout(2_000) { a.await() })
        assertEquals("done", withTimeout(2_000) { b.await() })
        ja.join()
        jb.join()
    }

    @Test
    fun `无订阅者时投递不抛异常`() {
        val bus = EventBus<String>()
        bus.emit("nobody")
    }

    @Test
    fun `不同实例互不串线`() = runBlocking {
        val a = EventBus<String>()
        val b = EventBus<String>()
        assertNotSame(a, b)
        val gotA = CompletableDeferred<String>()
        val gotB = CompletableDeferred<String>()
        val ja = launch(Dispatchers.Default) { gotA.complete(withTimeout(2_000) { a.events.first() }) }
        val jb = launch(Dispatchers.Default) { gotB.complete(withTimeout(2_000) { b.events.first() }) }
        delay(100)

        a.emit("A")
        assertEquals("A", withTimeout(2_000) { gotA.await() })
        delay(100)
        assertFalse(gotB.isCompleted)

        b.emit("B")
        assertEquals("B", withTimeout(2_000) { gotB.await() })
        ja.join()
        jb.join()
    }
}
