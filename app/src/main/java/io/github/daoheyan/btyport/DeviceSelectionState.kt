package io.github.daoheyan.btyport

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice

internal enum class PairingEventAction { IGNORE, REFRESH, COMPLETE, CANCEL }

/**
 * A bond that completes with no target picked here was started elsewhere (usually the host's
 * own pairing dialog), so it is selected unless its class says it cannot be a host: a band or
 * headset bonding meanwhile must not steal the selection. An unknown class keeps that behavior.
 */
internal fun pairingEventAction(pending: String?, address: String?, bondState: Int, deviceClass: Int?): PairingEventAction = when {
    address == null -> PairingEventAction.IGNORE
    bondState == BluetoothDevice.BOND_BONDED && pending == address -> PairingEventAction.COMPLETE
    bondState == BluetoothDevice.BOND_BONDED && pending == null && mayBeHost(deviceClass) -> PairingEventAction.COMPLETE
    bondState == BluetoothDevice.BOND_BONDED -> PairingEventAction.REFRESH
    bondState == BluetoothDevice.BOND_NONE && pending == address -> PairingEventAction.CANCEL
    else -> PairingEventAction.IGNORE
}

internal fun mayBeHost(deviceClass: Int?): Boolean {
    if (deviceClass == null) return true
    return when (deviceClass and MAJOR_MASK) {
        BluetoothClass.Device.Major.WEARABLE,
        BluetoothClass.Device.Major.HEALTH,
        BluetoothClass.Device.Major.TOY,
        BluetoothClass.Device.Major.PERIPHERAL,
        BluetoothClass.Device.Major.IMAGING -> false
        // TVs and set-top boxes share this major class with headsets and speakers.
        BluetoothClass.Device.Major.AUDIO_VIDEO -> deviceClass in AV_HOSTS
        else -> true
    }
}

private const val MAJOR_MASK = 0x1F00
private val AV_HOSTS = setOf(
    BluetoothClass.Device.AUDIO_VIDEO_SET_TOP_BOX,
    BluetoothClass.Device.AUDIO_VIDEO_VIDEO_MONITOR,
    BluetoothClass.Device.AUDIO_VIDEO_VIDEO_DISPLAY_AND_LOUDSPEAKER,
)

internal enum class RestoredPairingAction { COMPLETE, WAIT, CANCEL }

/** Reconcile the saved target with the framework, including broadcasts missed during recreation. */
internal fun restoredPairingAction(bondState: Int): RestoredPairingAction = when (bondState) {
    BluetoothDevice.BOND_BONDED -> RestoredPairingAction.COMPLETE
    BluetoothDevice.BOND_NONE -> RestoredPairingAction.CANCEL
    else -> RestoredPairingAction.WAIT
}

internal fun restoreDiscovery(savedActive: Boolean, frameworkActive: Boolean, pendingPairing: Boolean): Boolean =
    savedActive && frameworkActive && !pendingPairing
