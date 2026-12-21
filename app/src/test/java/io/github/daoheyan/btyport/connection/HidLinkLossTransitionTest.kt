package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothProfile
import android.os.Handler
import io.github.daoheyan.btyport.state.HidHardwareState
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * The six link-loss transitions documented on BluetoothController, cell by cell, after the
 * HidLinkSession refactor. Every row must also retire the captured input destination and publish
 * the absent host as hardware truth.
 */
class HidLinkLossTransitionTest {
    private val controller = BluetoothController
    private val address = "AA:BB:CC:DD:EE:01"
    private val pendingOther = "AA:BB:CC:DD:EE:09"
    private val host = BluetoothDevice(address)
    private lateinit var hid: BluetoothHidDevice
    private lateinit var callback: BluetoothHidDevice.Callback
    private val log = mutableListOf<String>()
    private val hardwareSeen = mutableListOf<HidHardwareState>()
    private var previousEvents: Any? = null

    private fun field(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }

    @Before fun start() {
        previousEvents = field("connectionEvents").get(controller)
        field("connectionEvents").set(controller, object : BluetoothController.ConnectionEvents {
            override fun disconnectSpp() { log += "spp" }
            override fun bluetoothUnavailable() { log += "unavailable" }
            override fun hidDisconnected() { log += "disconnected" }
            override fun connectionProblem(message: String) { log += "problem" }
            override fun hardwareChanged() { log += "hw"; hardwareSeen += controller.hardware.value }
        })
        Handler.reset()
    }

    @After fun stop() {
        controller.invalidateHidCallbacks()
        controller.binder.markUnregistered()
        controller.configureTouchpadMode(false)
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null, autoPair = true, radioReady = true)
        field("connectionEvents").set(controller, previousEvents)
        Handler.reset()
    }

    private data class Row(
        val spp: Boolean,
        val autoPair: Boolean,
        val pending: String?,
        val proxyKept: Boolean,
        val events: List<String>,
    )

    private fun connected(pending: String?): HidDestination {
        hid = BluetoothHidDevice()
        controller.setLinkStateForTest(radioReady = true)
        controller.invalidateHidCallbacks()
        // PTP: a link cleared after the descriptor would surface as (host, ptpActive=false).
        controller.configureTouchpadMode(true)
        controller.setLinkStateForTest(hid = hid, host = host, pending = pending, last = address, autoPair = true)
        callback = controller.callbackForNewHidRegistration(true, hid)
        controller.binder.markRegistered(true)
        log.clear()
        hardwareSeen.clear()
        assertEquals(HidHardwareState(address, ptpActive = true), controller.hardware.value)
        assertTrue("A connected host holds the wake lock", controller.wakeLock.wantsHeld)
        return checkNotNull(controller.captureActiveLink()) { "Fixture link is not ready" }
    }

    private fun verify(name: String, destination: HidDestination, row: Row) {
        assertNull("$name host", controller.hostDevice)
        assertEquals("$name proxy", if (row.proxyKept) hid else null, controller.hidProxy)
        assertEquals("$name autoPair", row.autoPair, controller.autoPairFlag)
        assertEquals("$name pending", row.pending, controller.pendingConnectAddress)
        assertEquals("$name SPP", row.spp, "spp" in log)
        assertEquals("$name notifications", row.events, log.filter { it != "spp" && it != "hw" })
        assertTrue("$name hardwareChanged", "hw" in log)
        assertTrue("$name published a half-cleared link: $hardwareSeen", hardwareSeen.none { it.connectedAddress != null })
        assertNull("$name hardware host", controller.hardware.value.connectedAddress)
        assertFalse("$name must release the wake lock", controller.wakeLock.wantsHeld)
        assertNotEquals("$name must retire captured input", destination, controller.captureActiveLink())
        assertFalse("$name must reject captured reports", controller.sendHidReportTo(destination, 1, byteArrayOf(0)))
    }

    @Test fun bluetoothTurnedOff() {
        val destination = connected(pending = pendingOther)
        controller.onBluetoothTurnedOff()
        verify("onBluetoothTurnedOff", destination,
            Row(spp = true, autoPair = true, pending = pendingOther, proxyKept = false, events = listOf("unavailable", "disconnected")))
    }

    @Test fun userDisconnect() {
        val destination = connected(pending = null)
        controller.disconnect(host, disableAutoPair = true)
        verify("disconnect", destination,
            Row(spp = true, autoPair = false, pending = null, proxyKept = true, events = listOf("disconnected")))
    }

    @Test fun shutdownDetach() {
        val destination = connected(pending = pendingOther)
        controller.prepareForShutdown()
        verify("prepareForShutdown", destination,
            Row(spp = false, autoPair = false, pending = null, proxyKept = false, events = emptyList()))
    }

    @Test fun platformDisconnected() {
        val destination = connected(pending = null)
        callback.onConnectionStateChanged(host, BluetoothProfile.STATE_DISCONNECTED)
        verify("onPlatformDisconnected", destination,
            Row(spp = true, autoPair = true, pending = null, proxyKept = true, events = listOf("disconnected")))
    }

    @Test fun profileServiceLost() {
        val destination = connected(pending = pendingOther)
        controller.onHidProfileServiceLost()
        verify("onHidProfileServiceLost", destination,
            Row(spp = false, autoPair = true, pending = pendingOther, proxyKept = false, events = listOf("disconnected")))
    }

    @Test fun registrationCallbacksRepublishTheDescriptorWithoutManualCalls() {
        connected(pending = null)
        controller.setLinkStateForTest(autoPair = false) // no recovery scheduling on Main
        callback.onAppStatusChanged(null, false)
        assertEquals(HidHardwareState(address, ptpActive = false), controller.hardware.value)
        assertTrue("hw" in log)

        log.clear()
        callback.onAppStatusChanged(null, true)
        assertEquals(HidHardwareState(address, ptpActive = true), controller.hardware.value)
        assertTrue("hw" in log)
    }

    @Test fun stuckConnectionAbandoned() {
        val destination = connected(pending = pendingOther)
        controller.abandonStuckConnection()
        verify("abandonStuckConnection", destination,
            Row(spp = false, autoPair = false, pending = null, proxyKept = true, events = emptyList()))
    }

    @Test fun detachHidProxyClearsHostWakeLockAndFiresDisconnected() {
        val destination = connected(pending = pendingOther)
        controller.detachHidProxy(hid)
        verify("detachHidProxy", destination,
            Row(spp = false, autoPair = true, pending = pendingOther, proxyKept = false, events = listOf("disconnected")))
    }

    @Test fun detachHidProxyIgnoresStaleProxyAndSkipsDisconnectedWithoutHost() {
        val stale = BluetoothHidDevice()
        connected(pending = null)
        controller.detachHidProxy(stale)
        assertSame(hid, controller.hidProxy)
        assertSame(host, controller.hostDevice)
        assertTrue(log.isEmpty())

        controller.setLinkStateForTest(hid = hid, host = null, pending = null, last = address, autoPair = true)
        log.clear()
        controller.detachHidProxy(hid)
        assertNull(controller.hidProxy)
        assertFalse("disconnected" in log)
    }

    @Test fun forgetDeviceAbortsTransitionWhenForgettingPendingTarget() {
        var aborted = 0
        field("connectionEvents").set(controller, object : BluetoothController.ConnectionEvents {
            override fun transitionAborted() { aborted++ }
        })
        controller.setLinkStateForTest(hid = null, host = null, pending = address, last = address, autoPair = true)
        controller.forgetDevice(address)
        assertNull(controller.pendingConnectAddress)
        assertNull(controller.lastConnectedAddress)
        assertEquals(1, aborted)

        controller.setLinkStateForTest(hid = null, host = null, pending = pendingOther, last = address, autoPair = true)
        controller.forgetDevice(address)
        assertEquals(pendingOther, controller.pendingConnectAddress)
        assertEquals(1, aborted)
    }

    @Test fun controlReportsUseCapturedProxyAndSwallowSecurityException() {
        connected(pending = null) // captured ptp=true, hid=hid
        // Valid PTP feature report id=6, length=1 returns data via captured hid.
        callback.onGetReport(host, 3, 6, 1)
        assertEquals(1, hid.replyReportCalls)
        assertArrayEquals(byteArrayOf(2), hid.lastReplyReport)

        // SecurityException from platform does not escape the HID callback.
        hid.controlReportFailure = SecurityException("revoked")
        callback.onSetReport(host, 3, 7, byteArrayOf(3))
        callback.onGetReport(host, 3, 6, 1)
        assertEquals(1, hid.reportErrorCalls)
        assertEquals(2, hid.replyReportCalls)

        // Once proxy is replaced, stale callback cannot call the old proxy.
        val replacement = BluetoothHidDevice()
        controller.setLinkStateForTest(hid = replacement, host = host, pending = null, last = address, autoPair = true)
        hid.controlReportFailure = null
        callback.onSetReport(host, 3, 7, byteArrayOf(3))
        callback.onGetReport(host, 3, 6, 1)
        assertEquals(1, hid.reportErrorCalls)
        assertEquals(2, hid.replyReportCalls)
        assertEquals(0, replacement.reportErrorCalls)
        assertEquals(0, replacement.replyReportCalls)
    }
}
