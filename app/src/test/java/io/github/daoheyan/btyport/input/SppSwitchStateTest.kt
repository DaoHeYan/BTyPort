package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.state.ConnectionState
import io.github.daoheyan.btyport.state.SppConnectionStatus
import io.github.daoheyan.btyport.state.SppPhase
import org.junit.Assert.*
import org.junit.Test

class SppSwitchStateTest {
    private val host = ConnectionState.Connected("A", "host", ptpActive = false)
    @Test fun onlyHandshakeReadyForTheCurrentHostTurnsTheSwitchOn() {
        for (phase in SppPhase.entries) {
            val state = SppSwitchState(SppConnectionStatus("A", phase).forConnection(host).phase)
            assertEquals(phase == SppPhase.READY, state.ready)
        }
    }

    @Test fun switchingHostsOrLosingHidCannotLeaveTheSwitchOn() {
        val old = SppConnectionStatus("A", SppPhase.READY)
        val unavailable = listOf(
            host.copy(address = "B"), ConnectionState.Idle,
            ConnectionState.Preparing("A"), ConnectionState.Connecting("A"),
            ConnectionState.Disconnecting("A", "B"),
            ConnectionState.Failed("A", "failure"),
        )
        for (connection in unavailable) {
            assertEquals(SppConnectionStatus(), old.forConnection(connection))
            assertFalse(SppSwitchState(old.forConnection(connection).phase).ready)
        }
    }

    @Test fun renamingOrEnablingPtpDoesNotChangeSppReadiness() {
        val ready = SppConnectionStatus("A", SppPhase.READY)
        assertEquals(ready, ready.forConnection(host.copy(name = "renamed", ptpActive = true)))
    }

    @Test fun tappingAnUncheckedPendingSwitchCancelsInsteadOfStartingAnotherAttempt() {
        for (phase in listOf(SppPhase.CONNECTING, SppPhase.HANDSHAKING, SppPhase.RETRYING)) {
            val state = SppSwitchState(phase)
            assertFalse(state.ready)
            assertEquals(SppSwitchState.Action.DISCONNECT, state.toggleAction)
        }
    }

    @Test fun aFailedAttemptCanBeRetriedAndAnEstablishedConnectionCanBeClosed() {
        assertEquals(SppSwitchState.Action.CONNECT,
            SppSwitchState(SppPhase.FAILED).toggleAction)
        assertEquals(SppSwitchState.Action.DISCONNECT,
            SppSwitchState(SppPhase.READY).toggleAction)
    }
}
