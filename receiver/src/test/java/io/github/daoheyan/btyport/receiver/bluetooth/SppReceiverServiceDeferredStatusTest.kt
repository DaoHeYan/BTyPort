package io.github.daoheyan.btyport.receiver.bluetooth

import io.github.daoheyan.btyport.receiver.state.ReceiverConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SppReceiverServiceDeferredStatusTest {
    @Test
    fun needsBluetoothRestartsWhenBluetoothIsAlreadyEnabled() {
        assertNull(
            SppReceiverService.resolveDeferredBluetoothStatus(
                status = ReceiverConnectionStatus.NEEDS_BLUETOOTH,
                bluetoothEnabled = true,
                hasBondedDevice = false,
            ),
        )
        assertEquals(
            ReceiverConnectionStatus.NEEDS_BLUETOOTH,
            SppReceiverService.resolveDeferredBluetoothStatus(
                status = ReceiverConnectionStatus.NEEDS_BLUETOOTH,
                bluetoothEnabled = false,
                hasBondedDevice = true,
            ),
        )
    }

    @Test
    fun needsPairedDeviceRestartsWhenBondedOrEscalatesToNeedsBluetooth() {
        assertNull(
            SppReceiverService.resolveDeferredBluetoothStatus(
                status = ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE,
                bluetoothEnabled = true,
                hasBondedDevice = true,
            ),
        )
        assertEquals(
            ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE,
            SppReceiverService.resolveDeferredBluetoothStatus(
                status = ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE,
                bluetoothEnabled = true,
                hasBondedDevice = false,
            ),
        )
        assertEquals(
            ReceiverConnectionStatus.NEEDS_BLUETOOTH,
            SppReceiverService.resolveDeferredBluetoothStatus(
                status = ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE,
                bluetoothEnabled = false,
                hasBondedDevice = true,
            ),
        )
    }
}
