package io.github.daoheyan.btyport.state

/**
 * Process-wide HID connection contract. SPP readiness belongs to SppConnectionStatus.
 *
 * The model intentionally stores stable values instead of [android.bluetooth.BluetoothDevice]:
 * it can be observed by UI code without retaining framework handles or requiring Bluetooth
 * permission merely to compare state.
 */
sealed interface ConnectionState {
    data object Idle : ConnectionState

    data class Preparing(val targetAddress: String) : ConnectionState

    data class Connecting(val targetAddress: String) : ConnectionState

    data class Connected(
        val address: String,
        val name: String?,
        val ptpActive: Boolean,
    ) : ConnectionState {
        val displayName: String get() = name?.takeIf { it.isNotBlank() } ?: address
    }

    data class Disconnecting(
        val currentAddress: String?,
        val nextTargetAddress: String?,
    ) : ConnectionState

    data class Failed(
        val targetAddress: String?,
        val message: String,
    ) : ConnectionState
}

/** One-shot information that must not be replayed as durable connection state. */
sealed interface ConnectionNotice {
    data class SppStatus(val event: SppStatusEvent) : ConnectionNotice
}

internal sealed interface ConnectionEvent {
    data class ConnectRequested(val address: String, val hardwareReady: Boolean) : ConnectionEvent
    data class DisconnectRequested(
        val currentAddress: String?,
        val nextTargetAddress: String?,
    ) : ConnectionEvent
    data class HidConnected(val address: String, val name: String?, val ptpActive: Boolean) : ConnectionEvent
    data object HidDisconnected : ConnectionEvent
    data class ConnectedNameChanged(val displayName: String) : ConnectionEvent
    /** A Preparing/Connecting/Disconnecting transaction stopped without completing. */
    data object TransitionAborted : ConnectionEvent
    data class Problem(val message: String) : ConnectionEvent
    data object Reset : ConnectionEvent
}

internal object ConnectionStateReducer {
    fun reduce(current: ConnectionState, event: ConnectionEvent): ConnectionState = when (event) {
        is ConnectionEvent.ConnectRequested -> {
            if (current is ConnectionState.Connected && current.address == event.address) current
            else if (event.hardwareReady) ConnectionState.Connecting(event.address)
            else ConnectionState.Preparing(event.address)
        }
        is ConnectionEvent.DisconnectRequested -> ConnectionState.Disconnecting(
            currentAddress = event.currentAddress,
            nextTargetAddress = event.nextTargetAddress,
        )
        is ConnectionEvent.HidConnected -> ConnectionState.Connected(
            address = event.address,
            name = event.name,
            ptpActive = event.ptpActive,
        )
        ConnectionEvent.HidDisconnected -> {
            val next = (current as? ConnectionState.Disconnecting)?.nextTargetAddress
            if (next == null) ConnectionState.Idle else ConnectionState.Preparing(next)
        }
        is ConnectionEvent.ConnectedNameChanged -> if (current is ConnectionState.Connected) {
            current.copy(name = event.displayName)
        } else current
        ConnectionEvent.TransitionAborted -> when (current) {
            is ConnectionState.Preparing,
            is ConnectionState.Connecting,
            is ConnectionState.Disconnecting -> ConnectionState.Idle
            else -> current
        }
        is ConnectionEvent.Problem -> ConnectionState.Failed(
            targetAddress = when (current) {
                is ConnectionState.Preparing -> current.targetAddress
                is ConnectionState.Connecting -> current.targetAddress
                is ConnectionState.Connected -> current.address
                is ConnectionState.Disconnecting -> current.nextTargetAddress ?: current.currentAddress
                is ConnectionState.Failed -> current.targetAddress
                ConnectionState.Idle -> null
            },
            message = event.message,
        )
        ConnectionEvent.Reset -> ConnectionState.Idle
    }
}

/** Hardware truth published by BluetoothController: the connected host and the active descriptor. */
data class HidHardwareState(
    val connectedAddress: String? = null,
    val ptpActive: Boolean = false,
)

/**
 * Projects transaction intent onto hardware truth. The connected host and descriptor come only from
 * [HidHardwareState]; the reducer contributes Preparing / Connecting / Disconnecting / Failed and the
 * display name. Without an active transition a connected host is always Connected and an absent host
 * is always Idle, so no caller has to reconcile the two by hand.
 */
internal object ConnectionStateProjection {
    fun project(
        intent: ConnectionState,
        hardware: HidHardwareState,
        displayName: (String) -> String?,
    ): ConnectionState {
        val host = hardware.connectedAddress
        fun connected(address: String, name: String? = displayName(address)) =
            ConnectionState.Connected(address, name, hardware.ptpActive)
        return when (intent) {
            ConnectionState.Idle -> if (host == null) ConnectionState.Idle else connected(host)
            is ConnectionState.Connected -> when (host) {
                null -> ConnectionState.Idle
                // Keep the resolved name; fill it in if the host was projected before its name was known.
                intent.address -> {
                    val name = intent.name ?: displayName(host)
                    if (intent.ptpActive == hardware.ptpActive && name == intent.name) intent else connected(host, name)
                }
                else -> connected(host)
            }
            // A pending connect completes as soon as its target is the connected host.
            is ConnectionState.Preparing -> if (host == intent.targetAddress) connected(host) else intent
            is ConnectionState.Connecting -> if (host == intent.targetAddress) connected(host) else intent
            // In progress until HidDisconnected / TransitionAborted, unless the next target already won.
            is ConnectionState.Disconnecting ->
                if (host != null && host != intent.currentAddress && host == intent.nextTargetAddress) connected(host)
                else intent
            // A reported failure stays visible until the next intent or connection event.
            is ConnectionState.Failed -> intent
        }
    }
}
