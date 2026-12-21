package io.github.daoheyan.btyport

import io.github.daoheyan.btyport.state.ConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplashStartupPolicyTest {

    @Test
    fun terminalStartupStatesAreConnectedAndFailedOnly() {
        assertTrue(SplashScreen.isTerminalStartupState(ConnectionState.Connected("00:11:22:33:44:55", "PC", false)))
        assertTrue(SplashScreen.isTerminalStartupState(ConnectionState.Failed("00:11:22:33:44:55", "error")))
        assertFalse(SplashScreen.isTerminalStartupState(ConnectionState.Idle))
        assertFalse(SplashScreen.isTerminalStartupState(ConnectionState.Preparing("00:11:22:33:44:55")))
        assertFalse(SplashScreen.isTerminalStartupState(ConnectionState.Connecting("00:11:22:33:44:55")))
        assertFalse(SplashScreen.isTerminalStartupState(ConnectionState.Disconnecting("00:11:22:33:44:55", null)))
    }

    @Test
    fun entersImmediatelyWhenServiceDidNotStartOrNoCandidate() {
        assertTrue(
            SplashScreen.shouldEnterMainImmediately(
                state = ConnectionState.Idle,
                serviceStarted = false,
                hasAutoConnectCandidate = true,
                nowMs = 1_000L,
                waitDeadlineMs = null,
            ),
        )
        assertTrue(
            SplashScreen.shouldEnterMainImmediately(
                state = ConnectionState.Idle,
                serviceStarted = true,
                hasAutoConnectCandidate = false,
                nowMs = 1_000L,
                waitDeadlineMs = null,
            ),
        )
    }

    @Test
    fun waitsWhileConnectingBeforeDeadlineAndEntersOnTerminalOrExpiry() {
        assertFalse(
            SplashScreen.shouldEnterMainImmediately(
                state = ConnectionState.Idle,
                serviceStarted = true,
                hasAutoConnectCandidate = true,
                nowMs = 1_000L,
                waitDeadlineMs = null,
            ),
        )
        assertFalse(
            SplashScreen.shouldEnterMainImmediately(
                state = ConnectionState.Connecting("00:11:22:33:44:55"),
                serviceStarted = true,
                hasAutoConnectCandidate = true,
                nowMs = 2_000L,
                waitDeadlineMs = 2_500L,
            ),
        )
        assertTrue(
            SplashScreen.shouldEnterMainImmediately(
                state = ConnectionState.Connected("00:11:22:33:44:55", "PC", false),
                serviceStarted = true,
                hasAutoConnectCandidate = true,
                nowMs = 1_400L,
                waitDeadlineMs = 2_500L,
            ),
        )
        assertTrue(
            SplashScreen.shouldEnterMainImmediately(
                state = ConnectionState.Failed("00:11:22:33:44:55", "error"),
                serviceStarted = true,
                hasAutoConnectCandidate = true,
                nowMs = 1_400L,
                waitDeadlineMs = 2_500L,
            ),
        )
        assertTrue(
            SplashScreen.shouldEnterMainImmediately(
                state = ConnectionState.Connecting("00:11:22:33:44:55"),
                serviceStarted = true,
                hasAutoConnectCandidate = true,
                nowMs = 2_500L,
                waitDeadlineMs = 2_500L,
            ),
        )
    }

    @Test
    fun remainingWaitMsNeverGoesNegative() {
        assertEquals(600L, SplashScreen.remainingWaitMs(nowMs = 1_900L, deadlineMs = 2_500L))
        assertEquals(0L, SplashScreen.remainingWaitMs(nowMs = 2_500L, deadlineMs = 2_500L))
        assertEquals(0L, SplashScreen.remainingWaitMs(nowMs = 4_000L, deadlineMs = 2_500L))
    }
}
