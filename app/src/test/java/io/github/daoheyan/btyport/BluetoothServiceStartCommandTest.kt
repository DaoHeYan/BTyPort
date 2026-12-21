package io.github.daoheyan.btyport

import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothServiceStartCommandTest {
    @Test fun normalAndNullIntentsStartRuntimeWhenPermitted() {
        assertEquals(
            BluetoothService.StartCommandDecision.START_RUNTIME,
            BluetoothService.resolveStartCommand(
                action = null,
                hasPermission = true,
                isAcceptingCommands = false,
                isClosing = false,
            ),
        )
        assertEquals(
            BluetoothService.StartCommandDecision.START_RUNTIME,
            BluetoothService.resolveStartCommand(
                action = "other",
                hasPermission = true,
                isAcceptingCommands = true,
                isClosing = false,
            ),
        )
    }

    @Test fun keepStartedPreservesActiveRuntimeAndAvoidsRevivingShutdown() {
        assertEquals(
            BluetoothService.StartCommandDecision.KEEP_STARTED,
            BluetoothService.resolveStartCommand(
                action = BluetoothService.ACTION_KEEP_STARTED,
                hasPermission = true,
                isAcceptingCommands = true,
                isClosing = false,
            ),
        )
        assertEquals(
            BluetoothService.StartCommandDecision.KEEP_DURING_SHUTDOWN,
            BluetoothService.resolveStartCommand(
                action = BluetoothService.ACTION_KEEP_STARTED,
                hasPermission = true,
                isAcceptingCommands = false,
                isClosing = true,
            ),
        )
        assertEquals(
            BluetoothService.StartCommandDecision.STOP_STALE_KEEP,
            BluetoothService.resolveStartCommand(
                action = BluetoothService.ACTION_KEEP_STARTED,
                hasPermission = true,
                isAcceptingCommands = false,
                isClosing = false,
            ),
        )
    }

    @Test fun missingPermissionAlwaysStops() {
        assertEquals(
            BluetoothService.StartCommandDecision.STOP_MISSING_PERMISSION,
            BluetoothService.resolveStartCommand(
                action = BluetoothService.ACTION_KEEP_STARTED,
                hasPermission = false,
                isAcceptingCommands = true,
                isClosing = false,
            ),
        )
    }
}
