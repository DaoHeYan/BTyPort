package io.github.daoheyan.btyport.receiver.bluetooth

import io.github.daoheyan.btyport.receiver.state.ReceiverConnectionStatus

internal object ReceiverRecoveryPolicy {
    enum class Signal {
        BLUETOOTH_READY,
        BONDED_DEVICE_AVAILABLE,
    }

    fun shouldRestart(
        listeningRequested: Boolean,
        status: ReceiverConnectionStatus,
        signal: Signal,
    ): Boolean {
        if (!listeningRequested) return false
        return when (signal) {
            Signal.BLUETOOTH_READY -> status == ReceiverConnectionStatus.NEEDS_BLUETOOTH
            Signal.BONDED_DEVICE_AVAILABLE ->
                status == ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE
        }
    }

    fun shouldStartAutomatically(
        listeningAllowed: Boolean,
        serviceCreated: Boolean,
        status: ReceiverConnectionStatus,
    ): Boolean = listeningAllowed && (
        !serviceCreated ||
        status == ReceiverConnectionStatus.STOPPED ||
        status == ReceiverConnectionStatus.NEEDS_PERMISSION ||
        status == ReceiverConnectionStatus.NEEDS_INPUT_METHOD
    )
}
