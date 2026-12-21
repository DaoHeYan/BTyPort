package io.github.daoheyan.btyport

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BluetoothCleanupCompletionTest {
    @Test fun timedOutSppCannotReleaseRestartAfterHidReturns() {
        val barrier = ProcessLifecycleStateMachine()
        val token = barrier.beginCleanup()
        var initialized = 0
        var result: Boolean? = null
        val completion = BluetoothCleanupCompletion {
            result = it
            barrier.finishCleanup(token)
        }
        assertFalse(barrier.runOrDefer(Any(), { initialized++ }, { fail("Cleanup owns resources") }))
        // Timeout permitted a best-effort HID attempt, but SPP is still blocked.
        completion.hidFinished(false)
        assertNull(result)
        assertEquals(0, initialized)
        completion.sppFinished(true)
        assertEquals(false, result)
        assertEquals(1, initialized)
        completion.sppFinished(true)
        completion.hidFinished(true)
        assertEquals(1, initialized)
    }

    @Test fun sppReturningFirstStillWaitsForHidAndRetainsCloseFailure() {
        val results = mutableListOf<Boolean>()
        val completion = BluetoothCleanupCompletion { results += it }
        completion.sppFinished(false)
        assertTrue(results.isEmpty())
        completion.hidFinished(true)
        assertEquals(listOf(false), results)
    }

    @Test fun simultaneousCompletionNotifiesOnceOutsideItsLock() {
        val calls = AtomicInteger()
        val errors = ConcurrentLinkedQueue<Throwable>()
        val go = CountDownLatch(1)
        val callbackReturned = CountDownLatch(1)
        lateinit var completion: BluetoothCleanupCompletion
        completion = BluetoothCleanupCompletion { clean ->
            assertTrue(clean)
            calls.incrementAndGet()
            // Another thread can re-enter while the callback is running.
            Thread { completion.sppFinished(false); callbackReturned.countDown() }.start()
            assertTrue(callbackReturned.await(2, TimeUnit.SECONDS))
        }
        val workers = listOf(
            Thread { runCatching { go.await(); completion.sppFinished(true) }.onFailure { errors.add(it) } },
            Thread { runCatching { go.await(); completion.hidFinished(true) }.onFailure { errors.add(it) } },
        )
        workers.forEach { it.start() }
        go.countDown()
        workers.forEach { it.join(3_000); assertFalse(it.isAlive) }
        assertEquals(1, calls.get())
        assertEquals(0L, callbackReturned.count)
        assertTrue(errors.toString(), errors.isEmpty())
    }
}
