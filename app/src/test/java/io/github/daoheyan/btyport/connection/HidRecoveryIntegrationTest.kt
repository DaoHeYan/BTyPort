package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothProfile
import android.os.Handler
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Exercises production Controller/Manager wiring against queued fake Android boundaries. */
class HidRecoveryIntegrationTest {
    private val controller = BluetoothController
    private val address = "AA:BB:CC:DD:EE:01"
    private val device = BluetoothDevice(address)
    private val hid = BluetoothHidDevice()
    private lateinit var manager: HidReconnectManager
    private lateinit var callback: BluetoothHidDevice.Callback
    private var previousEvents: Any? = null

    private fun field(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private val policy: PtpRecoveryPolicy get() = field("ptpRecovery").get(controller) as PtpRecoveryPolicy

    @Before fun start() {
        controller.setLinkStateForTest(radioReady = true)
        previousEvents = field("connectionEvents").get(controller)
        Handler.reset()
        controller.invalidateHidCallbacks()
        controller.setLinkStateForTest(hid = hid, host = null, pending = address, last = address, autoPair = true)
        controller.binder.markUnregistered()
        field("touchpadPtpMode").setBoolean(controller, true)
        policy.reset()
        callback = controller.callbackForNewHidRegistration()
        controller.binder.markRegistered(true)
        manager = HidReconnectManager(controller) { BluetoothDevice(it) }
    }

    @After fun stop() {
        if (::manager.isInitialized) manager.cancelAll()
        controller.invalidateHidCallbacks()
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null)
        field("connectionEvents").set(controller, previousEvents)
        controller.binder.markUnregistered()
        field("touchpadPtpMode").setBoolean(controller, false)
        Handler.reset()
    }

    @Test fun pollingWithoutCallbackStartsPtpClockAndClearsAclFailures() {
        assertEquals(1, policy.aclStalled(true, true)!!.count)
        manager.pollHidStateAndSync(device)
        Handler.advanceBy(500)
        assertSame(device, controller.hostDevice)
        assertNull(controller.pendingConnectAddress)
        assertTrue(policy.isConnected(address))
        assertEquals(1, policy.aclStalled(true, true)!!.count)
        assertEquals(1, policy.disconnected(SystemClock.now + 100, true, true, true)!!.count)
    }

    @Test fun coldStartConnectedQueryPublishesSamePolicyAndDescriptor() {
        controller.setLinkStateForTest(pending = null)
        controller.binder.markRegistered(true)
        var hardwareSeenByListener: io.github.daoheyan.btyport.state.HidHardwareState? = null
        field("connectionEvents").set(controller, object : BluetoothController.ConnectionEvents {
            override fun disconnectSpp() { }
            override fun bluetoothUnavailable() { }
            override fun hidConnected(hid: BluetoothHidDevice, device: BluetoothDevice) {
                hardwareSeenByListener = controller.hardware.value
            }
        })
        manager.autoConnectIfPossible()
        assertEquals(address, controller.hostDevice!!.address)
        assertTrue(policy.isConnected(address))
        // The descriptor is published as hardware truth before the connection listener runs.
        assertEquals(io.github.daoheyan.btyport.state.HidHardwareState(address, ptpActive = true), hardwareSeenByListener)
        assertEquals(1, policy.disconnected(100, true, true, true)!!.count)
    }

    @Test fun lateConnectedCallbackDoesNotRestartClockOrNotifyTwice() {
        var connected = 0
        field("connectionEvents").set(controller, object : BluetoothController.ConnectionEvents {
            override fun hidConnected(hid: BluetoothHidDevice, device: BluetoothDevice) { connected++ }
        })
        manager.pollHidStateAndSync(device)
        Handler.advanceBy(500)
        Handler.advanceBy(4_000)
        callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        assertEquals(1, connected)
        Handler.advanceBy(1_000)
        // Original connection is 5 seconds old; duplicate callback must not make it short-lived.
        assertNull(policy.disconnected(SystemClock.now, true, true, true))
    }

    @Test fun polledConnectionSchedulesStabilityResetAtOriginalEightSecondDeadline() {
        policy.connected(address, 0)
        policy.disconnected(1, true, true, true)
        manager.pollHidStateAndSync(device)
        Handler.advanceBy(500)
        Handler.advanceBy(7_999)
        // A normal CONNECTED duplicate must leave the existing deadline intact.
        callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        Handler.advanceBy(1)
        policy.connected(address, SystemClock.now)
        assertEquals(1, policy.disconnected(SystemClock.now + 1, true, true, true)!!.count)
    }

    @Test fun listenerCancellationCannotSkipConnectionPolicyPublication() {
        val cancelled = CancellationException("Subscriber cancelled")
        field("connectionEvents").set(controller, object : BluetoothController.ConnectionEvents {
            override fun hidConnected(hid: BluetoothHidDevice, device: BluetoothDevice) { throw cancelled }
        })
        try {
            callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
            fail("Cancellation must propagate")
        } catch (e: CancellationException) { assertSame(cancelled, e) }
        assertTrue(policy.isConnected(address))
        assertEquals(1, policy.disconnected(100, true, true, true)!!.count)
    }

    /** Fails (instead of hanging) if [owners] is still held by the thread running the listener. */
    private fun assertOwnerLockFree(owners: SessionOwner, where: String) {
        assertFalse("$where ran inside a guarded HID section", controller.effects.isDeferring)
        var acquired = false
        val other = Thread { owners.runCurrent { acquired = true } }.apply { isDaemon = true; start() }
        other.join(2_000)
        assertTrue("$where held the HID owner lock while calling the listener", acquired)
    }

    @Test fun listenersRunOutsideHidOwnerLocksAndMayReenter() {
        val owners = field("hidCallbackOwners").get(controller) as SessionOwner
        val calls = mutableListOf<String>()
        field("connectionEvents").set(controller, object : BluetoothController.ConnectionEvents {
            override fun hidConnected(hid: BluetoothHidDevice, device: BluetoothDevice) {
                assertOwnerLockFree(owners, "hidConnected")
                // Re-entering the controller from a listener must not deadlock or observe a half transition.
                assertSame(device, controller.hostDevice)
                owners.runCurrent { calls += "connected" }
            }
            override fun hidDisconnected() {
                assertOwnerLockFree(owners, "hidDisconnected")
                assertNull(controller.hostDevice)
                calls += "disconnected"
            }
            override fun disconnectSpp() {
                assertOwnerLockFree(owners, "disconnectSpp")
                calls += "spp"
            }
            override fun connectionProblem(message: String) {
                assertOwnerLockFree(owners, "connectionProblem")
                controller.invalidateHidCallbacks()
                calls += "problem"
            }
        })
        callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        callback.onConnectionStateChanged(device, BluetoothProfile.STATE_DISCONNECTED)
        owners.runCurrent {
            controller.fireProblem("stuck")
            assertFalse("Problem must wait for the owner lock to be released", "problem" in calls)
        }
        assertEquals(listOf("connected", "spp", "disconnected", "problem"), calls)
    }

    @Test fun staleProxyOrWrongTargetCannotPublishConnection() {
        assertFalse(controller.acceptHidConnection(device, BluetoothHidDevice()))
        assertFalse(controller.acceptHidConnection(BluetoothDevice("AA:BB:CC:DD:EE:02"), hid))
        assertNull(controller.hostDevice)
        assertFalse(policy.isConnected(address))
    }

    @Test fun threePolledShortConnectionsStopAutomaticRecovery() {
        repeat(3) { attempt ->
            controller.setLinkStateForTest(pending = address)
            manager.pollHidStateAndSync(device)
            Handler.advanceBy(500)
            Handler.advanceBy(100)
            callback.onConnectionStateChanged(device, BluetoothProfile.STATE_DISCONNECTED)
            assertEquals(attempt < 2, controller.autoPairFlag)
        }
        Handler.advanceBy(30_000)
        assertNull(controller.hostDevice)
        assertEquals(0, hid.connectCalls)
    }

    private fun disconnectedPlatform() {
        hid.state = BluetoothProfile.STATE_DISCONNECTED
        controller.binder.markRegistered(true)
    }

    @Test fun rejectedAutomaticConnectRollsBackAndRetriesWithoutStuckTimeout() {
        disconnectedPlatform()
        hid.accepted = false
        var problems = 0
        field("connectionEvents").set(controller, object : BluetoothController.ConnectionEvents {
            override fun connectionProblem(message: String) { problems++ }
        })
        manager.autoConnectIfPossible()
        assertNull(controller.pendingConnectAddress)
        assertEquals(1, hid.connectCalls)
        Handler.advanceBy(2_999)
        assertEquals(1, hid.connectCalls)
        Handler.advanceBy(1)
        assertEquals(2, hid.connectCalls)
        assertNull(controller.pendingConnectAddress)
        Handler.advanceBy(30_000)
        assertTrue(controller.autoPairFlag)
        assertEquals(0, problems)
    }

    @Test fun permissionFailureRollsBackAndAnAcceptedRetryKeepsPendingUntilCallback() {
        disconnectedPlatform()
        hid.failure = SecurityException("Permission revoked")
        manager.autoConnectIfPossible()
        assertNull(controller.pendingConnectAddress)
        hid.failure = null
        Handler.advanceBy(3_000)
        assertEquals(2, hid.connectCalls)
        assertEquals(address, controller.pendingConnectAddress)
        hid.state = BluetoothProfile.STATE_CONNECTED
        callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        Handler.advanceBy(30_000)
        assertSame(device, controller.hostDevice)
        assertTrue(controller.autoPairFlag)
        assertEquals(2, hid.connectCalls)
    }

    @Test fun readinessAttemptRetainsPtpFailureCountsAndSiblingPoll() {
        disconnectedPlatform()
        policy.connected(address, 0)
        policy.disconnected(1, true, true, true)
        policy.aclStalled(true, true)
        policy.aclStalled(true, true)
        manager.pollHidStateAndSync(device)
        manager.triggerHidConnectWhenReady(address)
        assertEquals(1, hid.connectCalls)
        assertEquals(3, policy.aclStalled(true, true)!!.count)
        policy.connected(address, 0)
        assertEquals(2, policy.disconnected(1, true, true, true)!!.count)
        hid.state = BluetoothProfile.STATE_CONNECTED
        Handler.advanceBy(500)
        assertSame(device, controller.hostDevice)
        assertTrue(policy.isConnected(address))
    }

    @Test fun rejectedReadinessAttemptUsesTheSameRollbackAndBackoff() {
        disconnectedPlatform()
        hid.accepted = false
        manager.triggerHidConnectWhenReady(address)
        assertNull(controller.pendingConnectAddress)
        Handler.advanceBy(3_000)
        assertEquals(2, hid.connectCalls)
        assertNull(controller.pendingConnectAddress)
    }

    @Test fun readinessDoesNotDuplicateAnAlreadyConnectingRequest() {
        disconnectedPlatform()
        hid.state = BluetoothProfile.STATE_CONNECTING
        manager.triggerHidConnectWhenReady(address)
        assertEquals(0, hid.connectCalls)
        assertEquals(address, controller.pendingConnectAddress)
    }

    @Test fun unknownAutomaticConnectFailurePropagatesAfterRemovingPendingAndWatchdog() {
        disconnectedPlatform()
        val original = IllegalStateException("Platform implementation bug")
        hid.failure = original
        try {
            manager.autoConnectIfPossible()
            fail("Unknown failure must propagate")
        } catch (e: IllegalStateException) { assertSame(original, e) }
        assertNull(controller.pendingConnectAddress)
        Handler.advanceBy(30_000)
        assertTrue(controller.autoPairFlag)
        assertEquals(1, hid.connectCalls)
    }

    @Test fun automaticConnectCancellationPropagatesAfterRollback() {
        disconnectedPlatform()
        val cancelled = CancellationException("Connect cancelled")
        hid.failure = cancelled
        try {
            manager.autoConnectIfPossible()
            fail("Cancellation must propagate")
        } catch (e: CancellationException) { assertSame(cancelled, e) }
        assertNull(controller.pendingConnectAddress)
        Handler.advanceBy(30_000)
        assertTrue(controller.autoPairFlag)
        assertEquals(1, hid.connectCalls)
    }

    @Test fun rejectedOldAttemptCannotClearSameAddressReplacementOrItsWatchdog() {
        disconnectedPlatform()
        hid.accepted = false
        hid.duringConnect = Runnable {
            manager.cancelAll()
            controller.setLinkStateForTest(pending = address)
            manager.startStateWatchdog(address, BluetoothProfile.STATE_CONNECTING)
            hid.state = BluetoothProfile.STATE_CONNECTING
        }
        manager.autoConnectIfPossible()
        assertEquals(address, controller.pendingConnectAddress)
        Handler.advanceBy(29_999)
        assertEquals(address, controller.pendingConnectAddress)
        assertEquals(1, hid.connectCalls)
        Handler.advanceBy(1)
        assertNull(controller.pendingConnectAddress)
        assertFalse(controller.autoPairFlag)
    }

    @Test fun synchronousConnectedCallbackBeforeFalseReturnKeepsConfirmedConnection() {
        disconnectedPlatform()
        hid.accepted = false
        hid.duringConnect = Runnable {
            hid.state = BluetoothProfile.STATE_CONNECTED
            callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        }
        manager.autoConnectIfPossible()
        assertSame(device, controller.hostDevice)
        assertNull(controller.pendingConnectAddress)
        Handler.advanceBy(30_000)
        assertTrue(controller.autoPairFlag)
        assertEquals(1, hid.connectCalls)
    }

    @Test fun rejectedOldAttemptCannotClearDifferentTargetReplacement() {
        disconnectedPlatform()
        val nextAddress = "AA:BB:CC:DD:EE:02"
        hid.accepted = false
        hid.duringConnect = Runnable {
            manager.cancelAll()
            controller.setLinkStateForTest(last = nextAddress, pending = nextAddress)
            manager.startStateWatchdog(nextAddress, BluetoothProfile.STATE_CONNECTING)
            hid.state = BluetoothProfile.STATE_CONNECTING
        }
        manager.autoConnectIfPossible()
        Handler.advanceBy(3_000)
        assertEquals(nextAddress, controller.pendingConnectAddress)
        assertEquals(1, hid.connectCalls)
        Handler.advanceBy(27_000)
        assertNull(controller.pendingConnectAddress)
        assertFalse(controller.autoPairFlag)
    }

    @Test fun newPendingAttemptToKnownHostPublishesANewConnectionClock() {
        callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        Handler.advanceBy(5_000)
        hid.state = BluetoothProfile.STATE_DISCONNECTED
        manager.autoConnectIfPossible()
        assertEquals(address, controller.pendingConnectAddress)
        Handler.advanceBy(100)
        hid.state = BluetoothProfile.STATE_CONNECTED
        callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        assertNull(controller.pendingConnectAddress)
        assertEquals(1, policy.disconnected(SystemClock.now + 100, true, true, true)!!.count)
    }

    @Test fun detachedRegisteredProxyCanRequestRegistrationAgainInSameProcess() {
        callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        val resources = controller.prepareForShutdown()
        assertSame(hid, resources.hid)
        assertNull(controller.hidProxy)
        assertFalse("Detached registration must not suppress a new proxy request", controller.binder.isHidAppRegistered)
        assertEquals(0, Handler.pendingCount())
        controller.setLinkStateForTest(autoPair = true)
        // No Context in this fixture: the attempted proxy request is rejected, but must
        // still enter its bounded retry rather than remain stuck in REGISTERED.
        controller.binder.ensureRegistration()
        assertEquals(1, Handler.pendingCount())
    }

    @Test fun systemAclConnectedAcceptsAlreadyConnectedHidHost() {
        hid.state = BluetoothProfile.STATE_CONNECTED
        controller.setLinkStateForTest(hid = hid, host = null, pending = address, last = address, autoPair = true)
        controller.binder.markRegistered(true)
        controller.onSystemAclConnected(device)
        assertSame(device, controller.hostDevice)
        assertNull(controller.pendingConnectAddress)
        assertEquals(0, hid.connectCalls)
        assertTrue(policy.isConnected(address))
    }

    @Test fun stateWatchdogSynchronizesIfHidAlreadyConnected() {
        hid.state = BluetoothProfile.STATE_CONNECTING
        controller.setLinkStateForTest(hid = hid, host = null, pending = address, last = address, autoPair = true)
        controller.binder.markRegistered(true)
        manager.startStateWatchdog(address, BluetoothProfile.STATE_CONNECTING)
        hid.state = BluetoothProfile.STATE_CONNECTED
        Handler.advanceBy(30_000)
        assertEquals(address, controller.hostDevice?.address)
        assertNull(controller.pendingConnectAddress)
        assertTrue(controller.autoPairFlag)
    }

    @Test fun stateWatchdogHandlesMissingDisconnectedCallbackForConnectedHost() {
        var disconnected = 0
        var sppDisconnected = 0
        field("connectionEvents").set(controller, object : BluetoothController.ConnectionEvents {
            override fun hidDisconnected() { disconnected++ }
            override fun disconnectSpp() { sppDisconnected++ }
        })
        hid.state = BluetoothProfile.STATE_CONNECTED
        callback.onConnectionStateChanged(device, BluetoothProfile.STATE_CONNECTED)
        assertSame(device, controller.hostDevice)

        manager.startStateWatchdog(address, BluetoothProfile.STATE_DISCONNECTING)
        hid.state = BluetoothProfile.STATE_DISCONNECTED
        Handler.advanceBy(30_000)

        assertNull(controller.hostDevice)
        assertEquals(1, disconnected)
        assertEquals(1, sppDisconnected)
        assertEquals(0, hid.connectCalls)
        Handler.advanceBy(3_000)
        assertEquals(1, hid.connectCalls)
    }

    @Test fun stateWatchdogHandlesMissingDisconnectedCallbackForPendingConnect() {
        var disconnected = 0
        field("connectionEvents").set(controller, object : BluetoothController.ConnectionEvents {
            override fun hidDisconnected() { disconnected++ }
        })
        hid.state = BluetoothProfile.STATE_CONNECTING
        controller.setLinkStateForTest(hid = hid, host = null, pending = address, last = address, autoPair = true)
        controller.binder.markRegistered(true)
        manager.startStateWatchdog(address, BluetoothProfile.STATE_CONNECTING)

        hid.state = BluetoothProfile.STATE_DISCONNECTED
        Handler.advanceBy(30_000)

        assertNull(controller.pendingConnectAddress)
        assertEquals(1, disconnected)
        Handler.advanceBy(3_000)
        assertEquals(1, hid.connectCalls)
    }
}
