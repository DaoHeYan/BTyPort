package io.github.daoheyan.btyport.connection

import io.github.daoheyan.btyport.state.ConnectionState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InitialFailurePolicyTest {

    @Test
    fun defersOnlyInitialFailureOrUpdatesWhileAlreadyDeferred() {
        assertTrue(
            ConnectionCoordinator.shouldDeferInitialFailure(
                deferInitialFailure = true,
                previousState = null,
                hasPendingDeferral = false,
            ),
        )
        assertTrue(
            ConnectionCoordinator.shouldDeferInitialFailure(
                deferInitialFailure = true,
                previousState = ConnectionState.Failed("00:11:22:33:44:55", "old"),
                hasPendingDeferral = true,
            ),
        )
        assertFalse(
            ConnectionCoordinator.shouldDeferInitialFailure(
                deferInitialFailure = false,
                previousState = null,
                hasPendingDeferral = false,
            ),
        )
        assertFalse(
            ConnectionCoordinator.shouldDeferInitialFailure(
                deferInitialFailure = true,
                previousState = ConnectionState.Connecting("00:11:22:33:44:55"),
                hasPendingDeferral = false,
            ),
        )
    }

    @Test
    fun showsDeferredFailureOnlyWhenStillFailed() {
        assertTrue(ConnectionCoordinator.shouldShowDeferredFailure(ConnectionState.Failed("00:11:22:33:44:55", "err")))
        assertFalse(ConnectionCoordinator.shouldShowDeferredFailure(ConnectionState.Preparing("00:11:22:33:44:55")))
        assertFalse(ConnectionCoordinator.shouldShowDeferredFailure(ConnectionState.Connecting("00:11:22:33:44:55")))
        assertFalse(ConnectionCoordinator.shouldShowDeferredFailure(ConnectionState.Idle))
        assertFalse(ConnectionCoordinator.shouldShowDeferredFailure(ConnectionState.Connected("00:11:22:33:44:55", "PC", false)))
        assertFalse(ConnectionCoordinator.shouldShowDeferredFailure(ConnectionState.Disconnecting("00:11:22:33:44:55", null)))
    }
}
