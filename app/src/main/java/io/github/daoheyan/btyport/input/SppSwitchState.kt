package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.state.SppPhase

/** The switch reports availability for the current HID host, never a pending preference. */
data class SppSwitchState(val phase: SppPhase) {
    val ready: Boolean get() = phase == SppPhase.READY
    val busy: Boolean get() = phase in setOf(SppPhase.CONNECTING, SppPhase.HANDSHAKING, SppPhase.RETRYING)
    val toggleAction: Action get() = if (ready || busy) Action.DISCONNECT else Action.CONNECT

    enum class Action { CONNECT, DISCONNECT }

}
