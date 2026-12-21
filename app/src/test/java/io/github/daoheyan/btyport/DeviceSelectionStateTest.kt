package io.github.daoheyan.btyport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceSelectionStateTest {
    private val a = "00:11:22:33:44:55"
    private val b = "AA:BB:CC:DD:EE:FF"
    // Android BluetoothDevice bond-state constants (the local JVM Bluetooth stub is intentionally small).
    private val none = 10
    private val bonding = 11
    private val bonded = 12

    // BluetoothClass.Device values (major class in bits 8-12).
    private val laptop = 0x010C
    private val phone = 0x020C
    private val tv = 0x043C
    private val headphones = 0x0418
    private val watch = 0x0704
    private val keyboard = 0x0540

    @Test fun whilePairingOnlyThePendingDeviceCompletes() {
        assertEquals(PairingEventAction.COMPLETE, pairingEventAction(a, a, bonded, watch))
        assertEquals(PairingEventAction.REFRESH, pairingEventAction(a, b, bonded, laptop))
        assertEquals(PairingEventAction.REFRESH, pairingEventAction(b, a, bonded, null))
        assertEquals(PairingEventAction.IGNORE, pairingEventAction(a, null, bonded, laptop))
    }

    @Test fun hostInitiatedBondCompletesUnlessTheClassCannotBeAHost() {
        for (host in listOf(laptop, phone, tv, null)) {
            assertEquals(PairingEventAction.COMPLETE, pairingEventAction(null, a, bonded, host))
        }
        for (accessory in listOf(headphones, watch, keyboard)) {
            assertEquals(PairingEventAction.REFRESH, pairingEventAction(null, a, bonded, accessory))
        }
    }

    @Test fun onlyPendingDeviceCanCancelPairing() {
        assertEquals(PairingEventAction.CANCEL, pairingEventAction(a, a, none, laptop))
        assertEquals(PairingEventAction.IGNORE, pairingEventAction(a, b, none, laptop))
        assertEquals(PairingEventAction.IGNORE, pairingEventAction(a, a, bonding, laptop))
        assertEquals(PairingEventAction.IGNORE, pairingEventAction(null, a, none, laptop))
    }

    @Test fun recreationReconcilesFrameworkBondState() {
        assertEquals(RestoredPairingAction.COMPLETE, restoredPairingAction(bonded))
        assertEquals(RestoredPairingAction.WAIT, restoredPairingAction(bonding))
        assertEquals(RestoredPairingAction.CANCEL, restoredPairingAction(none))
    }

    @Test fun recreationRestoresOnlyTheStillActiveDiscovery() {
        assertTrue(restoreDiscovery(savedActive = true, frameworkActive = true, pendingPairing = false))
        assertFalse(restoreDiscovery(savedActive = true, frameworkActive = false, pendingPairing = false))
        assertFalse(restoreDiscovery(savedActive = false, frameworkActive = true, pendingPairing = false))
        assertFalse(restoreDiscovery(savedActive = true, frameworkActive = true, pendingPairing = true))
    }
}
