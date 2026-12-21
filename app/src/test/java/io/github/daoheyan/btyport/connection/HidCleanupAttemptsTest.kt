package io.github.daoheyan.btyport.connection

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class HidCleanupAttemptsTest {
    @Test fun rejectedDisconnectStillAttemptsUnregisterAndClose() {
        val calls = mutableListOf<String>()
        val accepted = attemptHidCleanup(listOf(
            "disconnect" to { calls += "disconnect"; false },
            "unregister" to { calls += "unregister"; true },
            "close" to { calls += "close"; true },
        )) { _, _ -> fail("No permission error") }
        assertFalse(accepted)
        assertEquals(listOf("disconnect", "unregister", "close"), calls)
    }

    @Test fun permissionRevocationIsReportedAsFailureWithoutSkippingLaterCleanup() {
        val denied = SecurityException("Permission revoked")
        val failures = mutableListOf<Pair<String, SecurityException>>()
        var closed = false
        assertFalse(attemptHidCleanup(listOf(
            "disconnect" to { throw denied },
            "close" to { closed = true; true },
        )) { name, error -> failures += name to error })
        assertTrue(closed)
        assertEquals(listOf("disconnect" to denied), failures)
    }

    @Test fun unexpectedFailuresKeepOriginalCauseAfterAllCleanupAttempts() {
        val original = IllegalStateException("Disconnect implementation bug")
        val secondary = IllegalArgumentException("Unregister implementation bug")
        var closed = false
        try {
            attemptHidCleanup(listOf(
                "disconnect" to { throw original },
                "unregister" to { throw secondary },
                "close" to { closed = true; true },
            )) { _, _ -> fail("Unknown error is not permission revocation") }
            fail("Unknown failure must propagate")
        } catch (e: IllegalStateException) {
            assertSame(original, e)
            assertEquals(listOf(secondary), e.suppressed.toList())
        }
        assertTrue(closed)
    }

    @Test fun cancellationPropagatesImmediatelyInsteadOfReturningOrdinaryFailure() {
        val cancelled = CancellationException("Cleanup cancelled")
        var closed = false
        try {
            attemptHidCleanup(listOf(
                "disconnect" to { throw cancelled },
                "close" to { closed = true; true },
            )) { _, _ -> fail("Cancellation is not permission revocation") }
            fail("Cancellation must propagate")
        } catch (e: CancellationException) { assertSame(cancelled, e) }
        assertFalse(closed)
    }

    @Test fun noOwnedResourceNeedsNoPlatformOperation() {
        assertTrue(attemptHidCleanup(emptyList()) { _, _ -> fail("No platform call was made") })
    }

    @Test fun cancellationRetainsAnEarlierUnknownFailureAsSuppressed() {
        val original = IllegalStateException("Earlier cleanup failure")
        val cancelled = CancellationException("Cleanup cancelled later")
        var closed = false
        try {
            attemptHidCleanup(listOf(
                "disconnect" to { throw original },
                "unregister" to { throw cancelled },
                "close" to { closed = true; true },
            )) { _, _ -> fail("No permission error") }
            fail("Cancellation must propagate")
        } catch (e: CancellationException) {
            assertSame(cancelled, e)
            assertEquals(listOf(original), e.suppressed.toList())
        }
        assertFalse(closed)
    }
}
