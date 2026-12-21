package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothProfile
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Production transaction/Controller/recovery. The final connect is the platform seam. */
class HidSwitchTransitionTest {
    private val controller = BluetoothController
    private val hid = BluetoothHidDevice()
    private val old = BluetoothDevice("AA:BB:CC:DD:EE:01")
    private val next = "AA:BB:CC:DD:EE:02"
    private lateinit var callback: BluetoothHidDevice.Callback
    private val connected = mutableListOf<String>()
    private var resources = true

    @Before fun start() {
        controller.setLinkStateForTest(radioReady = true)
        Handler.reset()
        controller.invalidateHidCallbacks()
        controller.binder.markUnregistered()
        controller.configureTouchpadMode(false)
        controller.setLinkStateForTest(hid = hid, host = old, pending = null, last = old.address, autoPair = false)
        callback = controller.callbackForNewHidRegistration(false, hid)
        controller.binder.markRegistered(false)
        hid.state = BluetoothProfile.STATE_DISCONNECTED
        hid.duringDisconnect = Runnable {
            Handler(Looper.getMainLooper()).post {
                callback.onConnectionStateChanged(old, BluetoothProfile.STATE_DISCONNECTED)
            }
        }
        hid.duringUnregister = Runnable { callback.onAppStatusChanged(null, false) }
    }

    @After fun stop() = runBlocking {
        if (!controller.binder.isHidAppRegistered && controller.hidProxy === hid) {
            withTimeout(2_000) { while (hid.unregisterCalls == 0 || Handler.pendingCount() == 0) delay(1) }
            Handler.advanceBy(0)
        }
        controller.invalidateHidCallbacks()
        controller.binder.markUnregistered()
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null, autoPair = false)
        controller.configureTouchpadMode(false)
        Handler.reset()
    }

    private fun CoroutineScope.select(
        address: String = next,
        ptp: Boolean = false,
        switching: Boolean = true,
    ) = async(start = CoroutineStart.UNDISPATCHED) {
        ConnectionManager.switchTo(address, ptp, switching, { resources }, { connected += it; true })
    }

    @Test fun switchClosesOldLinkThenRetainsExplicitReregistrationRescue() = runBlocking {
        val selection = select()
        assertTrue("SPP close must complete before the HID transition", connected.isEmpty())
        Handler.advanceBy(0)
        assertTrue(selection.await())
        assertEquals(1, hid.disconnectCalls)
        assertFalse(controller.binder.isHidAppRegistered)
        withTimeout(2_000) { while (hid.unregisterCalls == 0) delay(1) }
        assertEquals(1, hid.unregisterCalls)
        assertEquals(listOf(next), connected)
    }

    @Test fun descriptorChangeAppliesBeforeReregistration() = runBlocking {
        val selection = select(ptp = true)
        Handler.advanceBy(0)
        assertTrue(selection.await())
        assertFalse(controller.binder.isHidAppRegistered)
        assertTrue(controller.touchpadPtpMode)
    }

    @Test fun serviceOwnerClosingBeforeSppCompletionCannotRegisterOrConnect() = runBlocking {
        val selection = select()
        resources = false
        Handler.advanceBy(0)
        assertFalse(selection.await())
        assertTrue(connected.isEmpty())
        assertEquals(0, hid.disconnectCalls)
        assertEquals(0, hid.unregisterCalls)
    }

    @Test fun cancellationBeforeSppCompletionCannotIssueHidDisconnectOrConnect() = runBlocking {
        val selection = select()
        selection.cancelAndJoin()
        Handler.advanceBy(0)
        assertSame(old, controller.hostDevice)
        assertEquals(0, hid.disconnectCalls)
        assertTrue(connected.isEmpty())
        assertEquals(0, hid.unregisterCalls)
    }

    @Test fun sameServiceRestartBeforeCloseCallbackCannotDisconnectReplacementResources() = runBlocking {
        val lifecycle = io.github.daoheyan.btyport.ProcessLifecycleStateMachine().apply {
            requestRunning()
            markInitialized()
        }
        val commands = ConnectionCommands(lifecycle)
        val selection = async(start = CoroutineStart.UNDISPATCHED) { commands.switchTo(next, false, true) }
        val closing = lifecycle.beginShutdown() as io.github.daoheyan.btyport.ProcessLifecycleStateMachine.ShutdownDecision.Closing
        lifecycle.requestRunning()
        lifecycle.finishShutdown(closing.closingGeneration, closing.cleanupToken)
        lifecycle.markInitialized() // RUNNING again; a Boolean-only gate would accept the old continuation.
        Handler.advanceBy(0)
        assertFalse(selection.await())
        assertSame(old, controller.hostDevice)
        assertEquals(0, hid.disconnectCalls)
        assertEquals(0, hid.connectCalls)
        assertEquals(0, hid.unregisterCalls)
    }

    @Test fun newerSelectionSupersedesPendingSelectionBeforeHidTransition() = runBlocking {
        val first = select()
        val replacementAddress = "AA:BB:CC:DD:EE:03"
        val replacement = select(replacementAddress, switching = false)
        Handler.advanceBy(0)
        assertFalse(first.await())
        assertTrue(replacement.await())
        assertEquals(listOf(replacementAddress), connected)
        assertEquals("Only the current selection may disconnect the old host", 1, hid.disconnectCalls)
        assertFalse("A live old host still requires rescue", controller.binder.isHidAppRegistered)
    }

    @Test fun selectingBWhileAIsPendingRunsOnlyTheNewSelection() = runBlocking {
        controller.setLinkStateForTest(host = null, pending = old.address, last = old.address, autoPair = true)
        val selection = select(next, switching = false)
        Handler.advanceBy(0)
        assertTrue(selection.await())
        assertEquals(listOf(next), connected)
        callback.onConnectionStateChanged(old, BluetoothProfile.STATE_CONNECTED)
        assertNull("A's old callback cannot publish a host after the switch", controller.hostDevice)
    }

    @Test fun disconnectInOrderWithNoHostStopsPendingConnectAndAutoPair() {
        controller.setLinkStateForTest(host = null, pending = old.address, last = old.address, autoPair = true)
        var completed: Boolean? = null
        ConnectionManager.disconnectInOrder(disableAutoPair = true) { completed = it }
        Handler.advanceBy(0)
        assertEquals(true, completed)
        assertFalse(controller.autoPairFlag)
        assertNull(controller.pendingConnectAddress)
        assertEquals(io.github.daoheyan.btyport.state.ConnectionState.Idle, ConnectionManager.state.value)
    }

    @Test fun disconnectInOrderDisconnectsHostThatConnectedDuringSppClose() {
        controller.setLinkStateForTest(host = null, pending = old.address, last = old.address, autoPair = true)
        var completed: Boolean? = null
        ConnectionManager.disconnectInOrder(disableAutoPair = true) { completed = it }
        controller.setLinkStateForTest(host = old, pending = null, last = old.address, autoPair = true)
        Handler.advanceBy(0)
        assertEquals(true, completed)
        assertEquals(1, hid.disconnectCalls)
        assertNull(controller.hostDevice)
        assertFalse(controller.autoPairFlag)
    }

    @Test fun disconnectInOrderAbortsAndPreservesReplacementHostWhenHostChangesDuringSppClose() {
        val replacement = BluetoothDevice("AA:BB:CC:DD:EE:03")
        var completed: Boolean? = null
        ConnectionManager.disconnectInOrder(disableAutoPair = true) { completed = it }
        controller.setLinkStateForTest(host = replacement, pending = null, last = replacement.address, autoPair = true)
        Handler.advanceBy(0)
        assertEquals(false, completed)
        assertEquals(0, hid.disconnectCalls)
        assertSame(replacement, controller.hostDevice)
        val state = ConnectionManager.state.value as io.github.daoheyan.btyport.state.ConnectionState.Connected
        assertEquals(replacement.address, state.address)
    }
}
