package io.github.daoheyan.btyport.connection

import io.github.daoheyan.btyport.state.ConnectionNotice
import io.github.daoheyan.btyport.state.ConnectionState
import io.github.daoheyan.btyport.state.SppConnectionStatus
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Read-only connection contract for UI and the notification shell.
 *
 * UI boundary rule:
 *  - **Observe** through [ConnectionStatus] (available before the Service binding exists, so a
 *    recreated Activity can render the process-wide state immediately).
 *  - **Command** only through `BtServiceBinding.commands` ([ConnectionCommands]). UI code never calls
 *    [ConnectionManager] or BluetoothController directly; with no binding there is no command path.
 */
interface ConnectionReadModel {
    val state: StateFlow<ConnectionState>
    val sppState: StateFlow<SppConnectionStatus>
    val notices: SharedFlow<ConnectionNotice>
    /** The connected HID host, derived from [state]. */
    val connectedAddress: String?
    /** SPP readiness for the connected host only, derived from [sppState] and [state]. */
    val currentSpp: SppConnectionStatus
}

/** The process-wide read model; delegates to [ConnectionManager] without exposing its commands. */
object ConnectionStatus : ConnectionReadModel by ConnectionManager
