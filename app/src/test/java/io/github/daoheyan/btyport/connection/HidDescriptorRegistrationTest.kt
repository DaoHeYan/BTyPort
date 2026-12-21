package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothProfile
import android.os.Handler
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import io.github.daoheyan.btyport.DescriptorCollection
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Real Binder/Controller/recovery wiring; Android boundaries only record requests. */
class HidDescriptorRegistrationTest {
    private val controller = BluetoothController
    private val hid = BluetoothHidDevice()
    private val device = BluetoothDevice("AA:BB:CC:DD:EE:01")

    @Before fun start() {
        controller.setLinkStateForTest(radioReady = true)
        Handler.reset()
        controller.invalidateHidCallbacks()
        controller.binder.markUnregistered()
        controller.setLinkStateForTest(hid = hid, host = null, pending = null, last = null, autoPair = false)
        controller.configureTouchpadMode(false)
        hid.duringUnregister = Runnable { hid.callbacks.last().onAppStatusChanged(null, false) }
    }

    private fun completeUnregister() = runBlocking {
        withTimeout(2_000) {
            while (hid.unregisterCalls == 0 || Handler.pendingCount() == 0) delay(1)
            Handler.advanceBy(0) // Deliver the actual release result to the production recovery.
        }
    }

    @After fun stop() {
        controller.invalidateHidCallbacks()
        controller.binder.markUnregistered()
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null, autoPair = false)
        controller.configureTouchpadMode(false)
        Handler.reset()
    }

    @Test fun settingsAreNotEvidenceOfRegistration() {
        controller.configureTouchpadMode(true)
        assertFalse(controller.ptpDescriptorActive)
        controller.ensureHidDescriptor()
        assertArrayEquals(DescriptorCollection.KEYBOARD_PTP, hid.registrations.single().descriptor)
        assertFalse(controller.ptpDescriptorActive)
        assertFalse(controller.isReadyForConnect)
        hid.callbacks.single().onAppStatusChanged(null, true)
        assertTrue(controller.ptpDescriptorActive)
        assertTrue(controller.isReadyForConnect)
        controller.configureTouchpadMode(false)
        assertTrue("Actual descriptor remains PTP until registration is replaced", controller.ptpDescriptorActive)
        assertFalse(controller.isReadyForConnect)
    }

    @Test fun changedIntentBeforeCallbackCannotRelabelOldSdpOrConnectWrongMode() {
        controller.configureTouchpadMode(true)
        controller.ensureHidDescriptor()
        val old = hid.callbacks.single()
        controller.configureTouchpadMode(false)
        repeat(3) { controller.ensureHidDescriptor() }
        assertEquals(1, hid.registrations.size)
        assertEquals(0, hid.unregisterCalls)
        old.onAppStatusChanged(null, true)
        completeUnregister()
        assertFalse(controller.isReadyForConnect)
        assertEquals(1, hid.unregisterCalls)
        assertEquals(0, hid.connectCalls)
        Handler.advanceBy(500)
        assertArrayEquals(DescriptorCollection.MOUSE_KEYBOARD_COMBO, hid.registrations.last().descriptor)
        hid.callbacks.last().onAppStatusChanged(null, true)
        assertTrue(controller.isReadyForConnect)
        assertEquals(false, controller.binder.registeredPtpMode)
        old.onAppStatusChanged(null, true)
        old.onAppStatusChanged(null, false)
        assertTrue(controller.isReadyForConnect)
        assertFalse(controller.ptpDescriptorActive)
    }

    @Test fun revertedIntentUsesAlreadySubmittedDescriptorWithoutUnregister() {
        controller.configureTouchpadMode(true)
        controller.ensureHidDescriptor()
        controller.configureTouchpadMode(false)
        controller.ensureHidDescriptor()
        controller.configureTouchpadMode(true)
        controller.ensureHidDescriptor()
        hid.callbacks.single().onAppStatusChanged(null, true)
        repeat(3) { controller.ensureHidDescriptor() }
        assertTrue(controller.isReadyForConnect)
        assertEquals(1, hid.registrations.size)
        assertEquals(0, hid.unregisterCalls)
        assertEquals(0, Handler.pendingCount())
    }

    @Test fun queryCannotProveDescriptorButOwnedConnectedCallbackCan() {
        controller.configureTouchpadMode(true)
        controller.ensureHidDescriptor()
        controller.setLinkStateForTest(last = device.address, pending = device.address)
        assertFalse(controller.acceptHidConnection(device, hid))
        assertNull(controller.hostDevice)
        hid.callbacks.single().onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        assertTrue(controller.isReadyForConnect)
        assertTrue(controller.ptpDescriptorActive)
        assertSame(device, controller.hostDevice)
    }

    @Test fun wrongModeConnectedCallbackCannotPublishHost() {
        controller.ensureHidDescriptor()
        controller.setLinkStateForTest(last = device.address, pending = device.address)
        controller.configureTouchpadMode(true)
        hid.callbacks.single().onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        assertNull(controller.hostDevice)
        assertFalse(controller.isReadyForConnect)
        completeUnregister()
        assertEquals(1, hid.unregisterCalls)
    }

    @Test fun retryAndProxyReplacementCannotReuseOldDescriptorProof() {
        controller.configureTouchpadMode(true)
        controller.ensureHidDescriptor()
        val old = hid.callbacks.single()
        controller.configureTouchpadMode(false)
        // The unanswered registration is released by uid before the retry.
        hid.duringUnregister = Runnable { old.onAppStatusChanged(null, false) }
        Handler.advanceBy(5_000)
        assertEquals(1, hid.registrations.size)
        completeUnregister()
        hid.duringUnregister = null
        assertEquals(2, hid.registrations.size)
        old.onAppStatusChanged(null, true)
        assertFalse(controller.isReadyForConnect)
        hid.callbacks.last().onAppStatusChanged(null, true)
        assertTrue(controller.isReadyForConnect)
        val replacement = BluetoothHidDevice()
        controller.binder.markUnregistered()
        controller.setLinkStateForTest(hid = replacement)
        old.onAppStatusChanged(null, true)
        hid.callbacks.last().onAppStatusChanged(null, true)
        assertFalse(controller.isReadyForConnect)
        assertNull(controller.binder.registeredPtpMode)
    }

    @Test fun explicitRescueStillReregistersMatchingDescriptorAndInvalidatesInputOwner() {
        controller.ensureHidDescriptor()
        hid.callbacks.single().onAppStatusChanged(null, true)
        val before = controller.inputSessionGeneration
        controller.reRegisterHidApp()
        completeUnregister()
        assertFalse(controller.isReadyForConnect)
        assertTrue(controller.inputSessionGeneration > before)
        Handler.advanceBy(500)
        hid.callbacks.last().onAppStatusChanged(null, true)
        assertTrue(controller.isReadyForConnect)
        assertEquals(2, hid.registrations.size)
        assertEquals(1, hid.unregisterCalls)
    }

    @Test fun rejectedRegistrationAndFalseStatusNeverAdvertiseDescriptor() {
        controller.configureTouchpadMode(true)
        hid.registerAccepted = false
        controller.ensureHidDescriptor()
        assertFalse(controller.isReadyForConnect)
        assertFalse(controller.ptpDescriptorActive)
        hid.callbacks.single().onAppStatusChanged(null, false)
        assertNull(controller.binder.registeredPtpMode)
        assertFalse(controller.isReadyForConnect)
    }

    @Test fun descriptorTransitionAndRegistrationLossRejectPreviouslyCapturedInput() {
        val lifecycle = io.github.daoheyan.btyport.ProcessLifecycleStateMachine().apply {
            requestRunning()
            markInitialized()
        }
        val commands = ConnectionCommands(lifecycle)
        controller.ensureHidDescriptor()
        hid.callbacks.single().onAppStatusChanged(null, true)
        controller.setLinkStateForTest(host = device)
        val destination = checkNotNull(commands.captureHidDestination())
        controller.configureTouchpadMode(true)
        assertNull(commands.captureHidDestination())
        assertFalse(commands.sendHidReportTo(destination, 1, ByteArray(8)))
        controller.configureTouchpadMode(false)
        hid.callbacks.single().onAppStatusChanged(null, false)
        hid.callbacks.single().onAppStatusChanged(null, true)
        assertTrue(controller.isReadyForConnect)
        assertNotEquals(destination.generation, commands.captureHidDestination()!!.generation)
        assertFalse(commands.sendHidReportTo(destination, 1, ByteArray(8)))
    }
}
