package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothProfile
import android.os.Handler
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Real controller/registration/reconnect logic; only the Android Bluetooth boundary is fake. */
class HidSelectionRecoveryTest {
    private val controller = BluetoothController
    private val hid = BluetoothHidDevice()
    private val a = "AA:BB:CC:DD:EE:01"
    private val b = "AA:BB:CC:DD:EE:02"
    private var originalAdapterOverride: BluetoothAdapter? = null
    private var originalContext: android.content.Context? = null

    @Before fun setup() {
        Handler.reset()
        originalAdapterOverride = controller.btAdapterOverrideForTest
        originalContext = controller.appContext
        controller.btAdapterOverrideForTest = BluetoothAdapter()
        controller.appContext = null
        controller.invalidateHidCallbacks()
        controller.binder.cancelRegistrationRecovery()
        controller.binder.markUnregistered()
        controller.configureTouchpadMode(false)
        controller.setLinkStateForTest(hid = hid, host = null, pending = null, last = null, autoPair = true, radioReady = true)
        hid.state = BluetoothProfile.STATE_DISCONNECTED
    }

    @After fun cleanup() {
        controller.invalidateHidCallbacks()
        controller.binder.cancelRegistrationRecovery()
        controller.binder.markUnregistered()
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null, autoPair = false)
        controller.configureTouchpadMode(false)
        controller.appContext = originalContext
        controller.btAdapterOverrideForTest = originalAdapterOverride
        Handler.reset()
    }

    @Test fun connectionRequestWaitsForRegistrationThenConnectsItsTarget() {
        controller.binder.ensureRegistration()
        assertEquals(1, hid.callbacks.size)
        assertFalse(controller.isReadyForConnect)
        assertTrue(controller.connect(a))
        assertEquals(a, controller.pendingConnectAddress)
        assertEquals(0, hid.connectCalls)

        val registration = hid.callbacks.single()
        registration.onAppStatusChanged(null, true)
        assertTrue(controller.isReadyForConnect)
        assertEquals(listOf(a), hid.connectedAddresses)
        assertEquals(a, controller.pendingConnectAddress)
        registration.onConnectionStateChanged(BluetoothDevice(a), BluetoothProfile.STATE_CONNECTED)
        assertEquals(a, controller.hostDevice?.address)
        assertNull(controller.pendingConnectAddress)
    }

    @Test fun selectingBWhileAIsConnectingRejectsLateACallback() {
        controller.binder.ensureRegistration()
        val registration = hid.callbacks.single()
        registration.onAppStatusChanged(null, true)
        assertTrue(controller.connect(a))
        assertEquals(a, controller.pendingConnectAddress)
        assertTrue(controller.connect(b))
        assertEquals(listOf(a), hid.disconnectedAddresses)
        assertEquals(listOf(a, b), hid.connectedAddresses)
        assertEquals(b, controller.pendingConnectAddress)

        registration.onConnectionStateChanged(BluetoothDevice(a), BluetoothProfile.STATE_CONNECTED)
        assertNull("A's late callback cannot become the selected host", controller.hostDevice)
        assertEquals(b, controller.pendingConnectAddress)
        registration.onConnectionStateChanged(BluetoothDevice(b), BluetoothProfile.STATE_CONNECTED)
        assertEquals(b, controller.hostDevice?.address)
        assertNull(controller.pendingConnectAddress)
    }

    @Test fun initWithoutBluetoothHardwareLeavesRadioNotReadyWithoutCrashing() {
        controller.btAdapterOverrideForTest = null
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null, radioReady = true)
        val noBluetoothContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSystemService(name: String): Any? = null
        }

        controller.init(noBluetoothContext)

        assertNull(controller.btAdapter)
        assertFalse(controller.hidRadioReady)
    }
}
