package io.github.daoheyan.btyport.connection

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class HidConnectAttemptTest {
    @Test fun acceptedRequestKeepsPendingIntentUntilPlatformCallback() {
        assertTrue(attemptHidConnect({ true }, { fail("Accepted intent must remain") },
            { fail("No permission failure") }))
    }

    @Test fun synchronousRejectionRollsBackOnce() {
        var rollbacks = 0
        assertFalse(attemptHidConnect({ false }, { rollbacks++ }, { fail("No permission failure") }))
        assertEquals(1, rollbacks)
    }

    @Test fun revokedPermissionReportsFalseAndRollsBack() {
        val denied = SecurityException("Permission revoked")
        val calls = mutableListOf<String>()
        assertFalse(attemptHidConnect({ throw denied }, { calls += "rollback" }, {
            assertSame(denied, it)
            calls += "permission"
        }))
        assertEquals(listOf("permission", "rollback"), calls)
    }

    @Test fun unexpectedArgumentFailureIsNotNormalizedToFalse() {
        val bug = IllegalArgumentException("Invalid internal HID operation")
        var rolledBack = false
        try {
            attemptHidConnect({ throw bug }, { rolledBack = true }, { fail("Not a permission failure") })
            fail("Unknown failure must propagate")
        } catch (e: IllegalArgumentException) { assertSame(bug, e) }
        assertTrue(rolledBack)
    }

    @Test fun cancellationRollsBackAndPropagates() {
        val cancelled = CancellationException("Connect cancelled")
        var rolledBack = false
        try {
            attemptHidConnect({ throw cancelled }, { rolledBack = true }, { fail("Not a permission failure") })
            fail("Cancellation must propagate")
        } catch (e: CancellationException) { assertSame(cancelled, e) }
        assertTrue(rolledBack)
    }

    @Test fun rollbackFailureDoesNotReplaceOriginalConnectFailure() {
        val bug = IllegalStateException("Connect implementation bug")
        val secondary = IllegalStateException("Watchdog cleanup bug")
        try {
            attemptHidConnect({ throw bug }, { throw secondary }, { fail("No permission failure") })
            fail("Unknown failure must propagate")
        } catch (e: IllegalStateException) {
            assertSame(bug, e)
            assertEquals(listOf(secondary), e.suppressed.toList())
        }
    }

    @Test fun rollbackFailureAfterRejectionCannotReturnOrdinaryFalse() {
        val bug = IllegalStateException("Rollback failed")
        try {
            attemptHidConnect({ false }, { throw bug }, { fail("No permission failure") })
            fail("Rollback failure must propagate")
        } catch (e: IllegalStateException) { assertSame(bug, e) }
    }

    @Test fun rollbackCancellationPropagatesWithOriginalFailure() {
        val bug = IllegalStateException("Connect failed")
        val cancelled = CancellationException("Rollback cancelled")
        try {
            attemptHidConnect({ throw bug }, { throw cancelled }, { fail("No permission failure") })
            fail("Cancellation must propagate")
        } catch (e: CancellationException) {
            assertSame(cancelled, e)
            assertEquals(listOf(bug), e.suppressed.toList())
        }
    }
}
