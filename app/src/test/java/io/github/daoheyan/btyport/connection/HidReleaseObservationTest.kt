package io.github.daoheyan.btyport.connection

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HidReleaseObservationTest {
    @Test fun timelyFalseStillCannotCompleteUntilActualPlatformCallReturns() = runBlocking {
        val observation = HidReleaseObservation(20)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val operation = observation.request(owner) {
                observation.consumeStatus(false)
                entered.countDown()
                check(release.await(2, TimeUnit.SECONDS))
                true
            }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            delay(30)
            assertFalse(operation.isCompleted)
            release.countDown()
            assertEquals(HidReleaseObservation.Result.CONFIRMED, withTimeout(1_000) { operation.await() })
        } finally { release.countDown(); owner.cancel() }
    }

    @Test fun waiterIsArmedBeforeSynchronousFalseAndDuplicateRequestsShareOneCall() = runBlocking {
        val observation = HidReleaseObservation(100)
        val calls = AtomicInteger()
        val operation = observation.request(this) {
            calls.incrementAndGet()
            assertTrue(observation.consumeStatus(false))
            true
        }
        assertSame(operation, observation.request(this) { error("Must not unregister twice") })
        assertEquals(HidReleaseObservation.Result.CONFIRMED, operation.await())
        assertEquals(1, calls.get())
        assertTrue(observation.isConfirmed)
        assertTrue(observation.consumeStatus(false))
        assertTrue(observation.consumeStatus(true))
        assertFalse(observation.isConfirmed)
        assertEquals(HidReleaseObservation.Result.CONFIRMED, operation.await())
    }

    @Test fun activeOrPreUnregisterFalseCannotConfirmRetiredRegistration() = runBlocking {
        val observation = HidReleaseObservation(10)
        assertFalse(observation.consumeStatus(false))
        observation.retire()
        assertTrue(observation.consumeStatus(false))
        assertEquals(HidReleaseObservation.Result.TIMED_OUT, observation.request(this) { true }.await())
    }

    @Test fun delayedFalseIsAcceptedAndOldTrueCannotReenterNormalCallbacks() = runBlocking {
        val observation = HidReleaseObservation(500)
        val requested = CompletableDeferred<Unit>()
        val operation = observation.request(this) { requested.complete(Unit); true }
        requested.await()
        assertFalse(operation.isCompleted)
        assertTrue(observation.consumeStatus(false))
        assertEquals(HidReleaseObservation.Result.CONFIRMED, operation.await())
        assertTrue(observation.consumeStatus(true))
    }

    @Test fun ownedCompletionCallbackStillProvesReleaseWhenCommandReturnsFalse() = runBlocking {
        val observation = HidReleaseObservation(100)
        val result = observation.request(this) { observation.consumeStatus(false); false }.await()
        assertEquals(HidReleaseObservation.Result.CONFIRMED, result)
        assertTrue(observation.isConfirmed)
    }

    @Test fun falseCommandReturnMustWaitForItsOwnedCompletionWithinTheDeadline() = runBlocking {
        val observation = HidReleaseObservation(500)
        val requested = CompletableDeferred<Unit>()
        val operation = observation.request(this) { requested.complete(Unit); false }
        requested.await()
        assertFalse(operation.isCompleted)
        observation.consumeStatus(false)
        assertEquals(HidReleaseObservation.Result.CONFIRMED, operation.await())
    }

    @Test fun rejectedCommandWithoutCompletionRemainsRejectedAfterTheDeadline() = runBlocking {
        val observation = HidReleaseObservation(10)
        assertEquals(HidReleaseObservation.Result.REJECTED, observation.request(this) { false }.await())
        observation.consumeStatus(false)
        assertFalse(observation.isConfirmed)
    }

    @Test fun falseThenTrueBeforeCommandReturnRemainsUnknown() = runBlocking {
        val observation = HidReleaseObservation(100)
        val result = observation.request(this) {
            observation.consumeStatus(false)
            observation.consumeStatus(true)
            true
        }.await()
        assertEquals(HidReleaseObservation.Result.REASSERTED, result)
    }

    @Test fun timeoutCannotBeUpgradedByLateFalseOrReissued() = runBlocking {
        val observation = HidReleaseObservation(10)
        val first = observation.request(this) { true }
        assertEquals(HidReleaseObservation.Result.TIMED_OUT, first.await())
        assertTrue(observation.consumeStatus(false))
        val again = observation.request(this) { error("Timed-out unregister is not replayed") }
        assertSame(first, again)
        assertEquals(HidReleaseObservation.Result.TIMED_OUT, again.await())
    }

    @Test fun observerCancellationCannotCompleteOrCancelBlockedPlatformWork() = runBlocking {
        val observation = HidReleaseObservation(10)
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val operation = observation.request(owner) {
                calls.incrementAndGet(); entered.countDown()
                check(release.await(2, TimeUnit.SECONDS))
                observation.consumeStatus(false)
                true
            }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            val waiter = launch { operation.await() }
            waiter.cancelAndJoin()
            delay(25)
            assertFalse("Callback deadline is not completion of a blocked Binder call", operation.isCompleted)
            assertFalse(observation.claimEmergency())
            assertSame(operation, observation.request(owner) { error("No duplicate work") })
            release.countDown()
            assertEquals("Late evidence cannot confirm release even though the Binder call finally returned",
                HidReleaseObservation.Result.TIMED_OUT, withTimeout(1_000) { operation.await() })
            assertEquals(1, calls.get())
        } finally { release.countDown(); owner.cancel() }
    }

    @Test fun emergencyNeverWaitsAndCannotBecomeConfirmed() = runBlocking {
        val observation = HidReleaseObservation(100)
        assertTrue(observation.claimEmergency())
        assertFalse(observation.claimEmergency())
        observation.consumeStatus(false)
        assertEquals(HidReleaseObservation.Result.EMERGENCY,
            observation.request(this) { error("Emergency already owns unregister") }.await())
    }
}
