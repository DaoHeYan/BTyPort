package io.github.daoheyan.btyport

import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class EmergencyShutdownTest {
    @Test fun expiredSppBudgetDoesNotReleaseCleanupBarrierUntilLateCloseReturns() {
        val barrier = ProcessLifecycleStateMachine()
        val token = barrier.beginCleanup()
        val callback = AtomicReference<(Boolean) -> Unit>()
        var initialized = 0
        assertFalse(barrier.runOrDefer(Any(), { initialized++ }, { fail("Old cleanup is pending") }))
        assertTrue(EmergencyShutdown.attempt(
            waitBudgetMs = 1_000,
            sppCloseBudgetMs = 0,
            markInterrupted = {},
            captureHidCleanup = { {} },
            requestSppClose = { callback.set(it) },
            onFinished = { barrier.finishCleanup(token) },
        ))
        assertEquals("Worker returned, but SPP is still closing", 0, initialized)
        callback.get().invoke(false)
        assertEquals(1, initialized)
        callback.get().invoke(true)
        assertEquals(1, initialized)
    }

    @Test fun throwingSppRequestCannotClaimOutstandingResourcesHaveReturned() {
        var finished = false
        assertTrue(EmergencyShutdown.attempt(
            waitBudgetMs = 1_000,
            sppCloseBudgetMs = 0,
            markInterrupted = {},
            captureHidCleanup = { {} },
            requestSppClose = { throw IllegalStateException("No completion evidence") },
            onFinished = { finished = true },
        ))
        assertFalse(finished)
    }

    @Test fun closeCompletionPrecedesHidTeardown() {
        val order = Collections.synchronizedList(mutableListOf<String>())
        assertTrue(EmergencyShutdown.attempt(
            waitBudgetMs = 1_000,
            sppCloseBudgetMs = 500,
            markInterrupted = { order += "interrupted" },
            captureHidCleanup = { { order += "hid" } },
            requestSppClose = { closed ->
                order += "spp-close"
                closed(true)
            },
        ))
        assertEquals(listOf("interrupted", "spp-close", "hid"), order)
    }

    @Test fun absentSppCallbackStillAllowsBoundedBestEffortHidAttempt() {
        val closeRequested = CountDownLatch(1)
        val hidAttempted = CountDownLatch(1)
        assertTrue(EmergencyShutdown.attempt(
            waitBudgetMs = 1_000,
            sppCloseBudgetMs = 10,
            markInterrupted = {},
            captureHidCleanup = { { hidAttempted.countDown() } },
            requestSppClose = { closeRequested.countDown() },
        ))
        assertEquals(0L, closeRequested.count)
        assertEquals(0L, hidAttempted.count)
    }

    @Test fun blockedHidCallDoesNotHoldTheCrashHandler() {
        val hidStarted = CountDownLatch(1)
        val releaseHid = CountDownLatch(1)
        try {
            assertFalse(EmergencyShutdown.attempt(
                waitBudgetMs = 50,
                sppCloseBudgetMs = 10,
                markInterrupted = {},
                captureHidCleanup = { {
                    hidStarted.countDown()
                    releaseHid.await(2, TimeUnit.SECONDS)
                    Unit
                } },
                requestSppClose = { it(true) },
            ))
            assertTrue(hidStarted.await(1, TimeUnit.SECONDS))
        } finally {
            releaseHid.countDown()
        }
    }

    @Test fun blockedCleanupBarrierDoesNotHoldTheCrashHandler() {
        val barrier = ProcessLifecycleStateMachine()
        val initializationEntered = CountDownLatch(1)
        val releaseInitialization = CountDownLatch(1)
        val cleanupFinished = CountDownLatch(1)
        val initializer = Thread {
            barrier.runOrDefer(Any(), {}, {
                initializationEntered.countDown()
                releaseInitialization.await(2, TimeUnit.SECONDS)
            })
        }.also { it.start() }
        assertTrue(initializationEntered.await(1, TimeUnit.SECONDS))
        var token: Long? = null
        try {
            assertFalse(EmergencyShutdown.attempt(
                waitBudgetMs = 50,
                sppCloseBudgetMs = 10,
                markInterrupted = {},
                captureHidCleanup = { {} },
                requestSppClose = { it(true) },
                beforeCleanup = { token = barrier.beginCleanup() },
                onFinished = {
                    token?.let(barrier::finishCleanup)
                    cleanupFinished.countDown()
                },
            ))
            assertEquals(1L, cleanupFinished.count)
            releaseInitialization.countDown()
            assertTrue(cleanupFinished.await(1, TimeUnit.SECONDS))
        } finally {
            releaseInitialization.countDown()
            initializer.join(1_000)
        }
    }
}
