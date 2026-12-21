package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.os.Handler
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HidShutdownObservationTest {
    @Test fun trueBeforeProxyCloseReturnsRevokesReleaseProof() = runBlocking {
        val resources = controller.prepareForShutdown()
        hid.duringUnregister = Runnable { callback.onAppStatusChanged(null, false) }
        var closed = false
        assertFalse(controller.disconnectAndCleanup(resources) {
            callback.onAppStatusChanged(null, true)
            closed = true
        })
        assertTrue(closed)
        assertFalse(checkNotNull(resources.release).observation.isConfirmed)
    }

    @Test fun shutdownAdoptsInFlightReregisterEvenAfterProfileLossWithoutDuplicateUnregister() = runBlocking {
        val entered = CountDownLatch(1)
        val returned = CountDownLatch(1)
        hid.duringUnregister = Runnable {
            entered.countDown()
            check(returned.await(2, TimeUnit.SECONDS))
            callback.onAppStatusChanged(null, false)
        }
        try {
            controller.reRegisterHidApp()
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            controller.setLinkStateForTest(hid = null) // Captured retirement still owns the old platform call.
            val resources = controller.prepareForShutdown()
            assertSame(hid, resources.hid)
            val closed = CopyOnWriteArrayList<BluetoothHidDevice>()
            val cleanup = async { controller.disconnectAndCleanup(resources) { closed += it } }
            delay(20)
            assertFalse(cleanup.isCompleted)
            assertTrue(closed.isEmpty())
            assertEquals(1, hid.unregisterCalls)
            returned.countDown()
            assertTrue(withTimeout(1_000) { cleanup.await() })
            Handler.advanceBy(10_000)
            assertEquals(1, hid.unregisterCalls)
            assertTrue(hid.registrations.isEmpty())
            assertEquals(listOf(hid), closed)
        } finally { returned.countDown() }
    }

    private val controller = BluetoothController
    private val hid = BluetoothHidDevice()
    private lateinit var callback: BluetoothHidDevice.Callback

    @Before fun start() {
        controller.setLinkStateForTest(radioReady = true)
        Handler.reset()
        controller.invalidateHidCallbacks()
        controller.binder.markUnregistered()
        controller.setLinkStateForTest(hid = hid, host = BluetoothDevice("AA:BB:CC:DD:EE:01"), autoPair = false)
        controller.configureTouchpadMode(false)
        callback = controller.callbackForNewHidRegistration(false, hid)
        controller.binder.markRegistered(false)
    }

    @After fun stop() {
        controller.prepareForShutdown()
        controller.binder.markUnregistered()
        Handler.reset()
    }

    private suspend fun awaitUnregister() = withTimeout(1_000) {
        while (hid.unregisterCalls == 0) delay(1)
    }

    @Test fun retiredCallbackConfirmsCleanupWithoutRestoringHostOrReadiness() = runBlocking {
        val resources = controller.prepareForShutdown()
        val closed = CopyOnWriteArrayList<BluetoothHidDevice>()
        val cleanup = async { controller.disconnectAndCleanup(resources) { closed += it } }
        awaitUnregister()
        assertFalse(cleanup.isCompleted)
        assertTrue(closed.isEmpty())
        callback.onAppStatusChanged(null, false)
        assertTrue(withTimeout(1_000) { cleanup.await() })
        callback.onAppStatusChanged(null, true)
        assertEquals(listOf(hid), closed)
        assertNull(controller.hostDevice)
        assertFalse(controller.isReadyForConnect)
    }

    @Test fun oldReleaseCannotCloseOrMutateReplacementRegistration() = runBlocking {
        val resources = controller.prepareForShutdown()
        val replacement = BluetoothHidDevice()
        controller.setLinkStateForTest(hid = replacement)
        controller.callbackForNewHidRegistration(false, replacement)
        controller.binder.markRegistered(false)
        val closed = CopyOnWriteArrayList<BluetoothHidDevice>()
        val cleanup = async { controller.disconnectAndCleanup(resources) { closed += it } }
        awaitUnregister()
        callback.onAppStatusChanged(null, false)
        assertTrue(withTimeout(1_000) { cleanup.await() })
        callback.onAppStatusChanged(null, true)
        assertEquals(listOf(hid), closed)
        assertSame(replacement, controller.hidProxy)
        assertTrue(controller.isReadyForConnect)
    }

    @Test fun timeoutStillClosesCapturedHandleButCannotClaimRelease() = runBlocking {
        val detached = controller.prepareForShutdown()
        val resources = detached.copy(release = BluetoothController.HidReleaseTarget(hid, HidReleaseObservation(10)))
        val closed = mutableListOf<BluetoothHidDevice>()
        assertFalse(controller.disconnectAndCleanup(resources) { closed += it })
        assertEquals(1, hid.unregisterCalls)
        assertEquals(listOf(hid), closed)
    }

    @Test fun unregisterBugStillClosesAndThenSurfacesOriginalFailure() = runBlocking {
        val resources = controller.prepareForShutdown()
        val failure = IllegalStateException("Platform bug")
        hid.duringUnregister = Runnable { throw failure }
        val closed = mutableListOf<BluetoothHidDevice>()
        try {
            controller.disconnectAndCleanup(resources) { closed += it }
            fail("Unknown error must be visible")
        } catch (e: IllegalStateException) { assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it === failure }) }
        assertEquals(listOf(hid), closed)
    }
}
