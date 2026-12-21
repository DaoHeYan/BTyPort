package io.github.daoheyan.btyport.connection

import org.junit.Assert.*
import org.junit.Test

class PtpRecoveryPolicyTest {
    private fun shortDisconnect(policy: PtpRecoveryPolicy, start: Long): PtpRecoveryPolicy.Failure {
        policy.connected("A", start)
        return checkNotNull(policy.disconnected(start + 1000, true, true, true))
    }

    @Test fun threeShortConnectionsStopAtTheExistingThreshold() {
        val policy = PtpRecoveryPolicy()
        assertFalse(shortDisconnect(policy, 0).shouldStop)
        assertFalse(shortDisconnect(policy, 2000).shouldStop)
        val third = shortDisconnect(policy, 4000)
        assertEquals(3, third.count)
        assertTrue(third.shouldStop)
    }

    @Test fun fiveSecondsIsHealthyAndClearsTheShortDisconnectStreak() {
        val policy = PtpRecoveryPolicy()
        shortDisconnect(policy, 0)
        policy.connected("A", 2000)
        assertEquals(2, policy.disconnected(6999, true, true, true)?.count)
        policy.connected("A", 8000)
        assertNull(policy.disconnected(13_000, true, true, true))
        assertEquals(1, shortDisconnect(policy, 14_000).count)
    }

    @Test fun pendingFailureDoesNotCountAsAConnectedHostFailure() {
        val policy = PtpRecoveryPolicy()
        shortDisconnect(policy, 0)
        repeat(3) { assertNull(policy.disconnected(2000, false, true, true)) }
        assertEquals(2, shortDisconnect(policy, 3000).count)
    }

    @Test fun disabledModeAndManualOffDoNotAccumulateFailures() {
        val policy = PtpRecoveryPolicy()
        repeat(3) {
            assertNull(policy.aclStalled(false, true))
            assertNull(policy.aclStalled(true, false))
            policy.connected("A", 1000L * it)
            assertNull(policy.disconnected(1000L * it + 1, true, false, true))
            policy.connected("A", 1000L * it + 2)
            assertNull(policy.disconnected(1000L * it + 3, true, true, false))
        }
        assertEquals(1, policy.aclStalled(true, true)?.count)
        assertEquals(1, shortDisconnect(policy, 5000).count)
    }

    @Test fun aclStallThresholdIsIndependentAndConnectedClearsOnlyAclFailures() {
        val policy = PtpRecoveryPolicy()
        shortDisconnect(policy, 0)
        assertFalse(checkNotNull(policy.aclStalled(true, true)).shouldStop)
        assertFalse(checkNotNull(policy.aclStalled(true, true)).shouldStop)
        assertTrue(checkNotNull(policy.aclStalled(true, true)).shouldStop)
        policy.connected("A", 2000)
        assertEquals(1, policy.aclStalled(true, true)?.count)
        assertEquals(2, policy.disconnected(3000, true, true, true)?.count)
    }

    @Test fun eightSecondStableTicketClearsTheStreakAndIsConsumedOnce() {
        val policy = PtpRecoveryPolicy()
        shortDisconnect(policy, 0)
        shortDisconnect(policy, 2000)
        val ticket = policy.connected("A", 4000)
        assertFalse(policy.markStable(ticket, 11_999))
        assertTrue(policy.markStable(ticket, 12_000))
        assertFalse(policy.markStable(ticket, 12_001))
        // A new CONNECTED can replace a host whose DISCONNECTED callback was absent.
        assertEquals(1, shortDisconnect(policy, 13_000).count)
    }

    @Test fun sameAddressReplacementRejectsTheOldStableTicketWithoutClearingTheNewStreak() {
        val policy = PtpRecoveryPolicy()
        val old = policy.connected("A", 0)
        assertEquals(1, policy.disconnected(1000, true, true, true)?.count)
        val current = policy.connected("A", 2000)
        assertFalse(policy.markStable(old, 8000))
        // Feed the delayed old timer at its real deadline, then a later short new connection.
        policy.connected("A", 9000)
        assertFalse(policy.markStable(current, 10_000))
        assertEquals(2, policy.disconnected(10_001, true, true, true)?.count)
    }

    @Test fun differentHostReplacementRejectsTheOldStableTicket() {
        val policy = PtpRecoveryPolicy()
        val old = policy.connected("A", 0)
        policy.connected("B", 1000)
        assertFalse(policy.markStable(old, 9000))
    }

    @Test fun resetAllowsManualRetryAndInvalidatesEveryOldTicket() {
        val policy = PtpRecoveryPolicy()
        shortDisconnect(policy, 0)
        shortDisconnect(policy, 2000)
        val old = policy.connected("A", 4000)
        policy.aclStalled(true, true)
        policy.reset()
        assertFalse(policy.markStable(old, 12_000))
        assertEquals(1, shortDisconnect(policy, 13_000).count)
        assertEquals(1, policy.aclStalled(true, true)?.count)
    }

    @Test fun shutdownInvalidationDoesNotInventAConnectionOrAcceptAnOldTimer() {
        val policy = PtpRecoveryPolicy()
        val old = policy.connected("A", 0)
        policy.invalidateConnection()
        assertFalse(policy.markStable(old, 8000))
        assertNull(policy.disconnected(1000, true, true, true))
    }

    @Test fun cancellingStabilityDoesNotEraseTheRecordedConnectionDuration() {
        val policy = PtpRecoveryPolicy()
        val old = policy.connected("A", 0)
        policy.cancelStability()
        assertFalse(policy.markStable(old, 8000))
        assertEquals(1, policy.disconnected(1000, true, true, true)?.count)
    }
}
