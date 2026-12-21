package io.github.daoheyan.btyport.state

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionStateReducerTest {
    @Test fun repeatedHidNotificationPreservesAnAlreadyReadySideChannel() {
        val ready = ConnectionState.Connected("A", "host", ptpActive = false)
        assertEquals(SppConnectionStatus("A", SppPhase.READY), SppConnectionStatus("A", SppPhase.READY).forConnection(ConnectionStateReducer.reduce(ready,
            ConnectionEvent.HidConnected("A", "host", ptpActive = false))))
    }
    @Test fun connectWaitsInPreparingUntilHardwareIsReady() {
        val state = ConnectionStateReducer.reduce(
            ConnectionState.Idle,
            ConnectionEvent.ConnectRequested("A", hardwareReady = false),
        )

        assertEquals(ConnectionState.Preparing("A"), state)
    }

    @Test fun readyConnectMovesToConnecting() {
        val state = ConnectionStateReducer.reduce(
            ConnectionState.Preparing("A"),
            ConnectionEvent.ConnectRequested("A", hardwareReady = true),
        )

        assertEquals(ConnectionState.Connecting("A"), state)
    }

    @Test fun duplicateConnectToCurrentDeviceIsNoOp() {
        val connected = ConnectionState.Connected("A", "host", ptpActive = false)

        assertEquals(
            connected,
            ConnectionStateReducer.reduce(
                connected,
                ConnectionEvent.ConnectRequested("A", hardwareReady = true),
            ),
        )
    }

    @Test fun abortedTransitionDropsOnlyTransactionIntent() {
        for (transition in listOf(
            ConnectionState.Preparing("A"),
            ConnectionState.Connecting("A"),
            ConnectionState.Disconnecting("A", "B"),
        )) {
            assertEquals(ConnectionState.Idle, ConnectionStateReducer.reduce(transition, ConnectionEvent.TransitionAborted))
        }
        val connected = ConnectionState.Connected("A", "host", ptpActive = false)
        val failed = ConnectionState.Failed("A", "failed")
        assertEquals(connected, ConnectionStateReducer.reduce(connected, ConnectionEvent.TransitionAborted))
        assertEquals(failed, ConnectionStateReducer.reduce(failed, ConnectionEvent.TransitionAborted))
    }

    @Test fun problemKeepsTheRelevantTarget() {
        val state = ConnectionStateReducer.reduce(
            ConnectionState.Disconnecting("A", "B"),
            ConnectionEvent.Problem("failed"),
        )

        assertEquals(ConnectionState.Failed("B", "failed"), state)
    }

    @Test fun completedSwitchRetainsTheNextIntent() {
        val state = ConnectionStateReducer.reduce(
            ConnectionState.Disconnecting("A", "B"),
            ConnectionEvent.HidDisconnected,
        )

        assertEquals(ConnectionState.Preparing("B"), state)
    }

    private fun project(intent: ConnectionState, host: String?, ptp: Boolean = false) =
        ConnectionStateProjection.project(intent, HidHardwareState(host, ptp)) { "name-$it" }

    @Test fun projectionFollowsHardwareWhenNoTransitionClaimsTheHost() {
        assertEquals(ConnectionState.Connected("A", "name-A", ptpActive = true), project(ConnectionState.Idle, "A", ptp = true))
        assertEquals(ConnectionState.Idle, project(ConnectionState.Connected("A", "host", false), null))
        assertEquals("A stale Connected must follow the actual host",
            ConnectionState.Connected("B", "name-B", false), project(ConnectionState.Connected("A", "host", false), "B"))
        assertEquals("The descriptor is hardware truth; the resolved name is kept",
            ConnectionState.Connected("A", "host", true), project(ConnectionState.Connected("A", "host", false), "A", ptp = true))
    }

    @Test fun projectionCompletesPendingConnectButKeepsOtherTransitions() {
        assertEquals(ConnectionState.Connected("A", "name-A", false), project(ConnectionState.Preparing("A"), "A"))
        assertEquals(ConnectionState.Connected("A", "name-A", false), project(ConnectionState.Connecting("A"), "A"))
        assertEquals(ConnectionState.Connecting("B"), project(ConnectionState.Connecting("B"), "A"))
        assertEquals(ConnectionState.Preparing("B"), project(ConnectionState.Preparing("B"), null))
        assertEquals("Disconnecting the current host stays in progress",
            ConnectionState.Disconnecting("A", "B"), project(ConnectionState.Disconnecting("A", "B"), "A"))
        assertEquals(ConnectionState.Disconnecting("A", null), project(ConnectionState.Disconnecting("A", null), null))
        assertEquals("The next target already connected ends the switch",
            ConnectionState.Connected("B", "name-B", false), project(ConnectionState.Disconnecting("A", "B"), "B"))
        assertEquals(ConnectionState.Failed("A", "x"), project(ConnectionState.Failed("A", "x"), "A"))
    }

    @Test fun abortedTransitionFallsBackToHardwareTruth() {
        val aborted = ConnectionStateReducer.reduce(ConnectionState.Disconnecting("A", null), ConnectionEvent.TransitionAborted)
        assertEquals(ConnectionState.Connected("A", "name-A", false), project(aborted, "A"))
        assertEquals(ConnectionState.Idle, project(aborted, null))
    }

    @Test fun displayNameChangesDoNotAlterConnectionFacts() {
        val connected = ConnectionState.Connected("A", "old", ptpActive = true)

        assertEquals(
            connected.copy(name = "new"),
            ConnectionStateReducer.reduce(connected, ConnectionEvent.ConnectedNameChanged("new")),
        )
    }

    @Test fun radioResetClearsEveryTransitionIncludingDeviceSwitch() {
        val switching = ConnectionState.Disconnecting("A", "B")

        assertEquals(
            ConnectionState.Idle,
            ConnectionStateReducer.reduce(switching, ConnectionEvent.Reset),
        )
        assertEquals(
            ConnectionState.Idle,
            ConnectionStateReducer.reduce(ConnectionState.Connecting("A"), ConnectionEvent.Reset),
        )
    }
}
