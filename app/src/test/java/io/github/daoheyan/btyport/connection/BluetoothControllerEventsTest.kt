package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class BluetoothControllerEventsTest {
    private val controller = BluetoothController
    private val eventsField = controller.javaClass.getDeclaredField("connectionEvents").apply { isAccessible = true }
    private var previousEvents: Any? = null

    @Before fun setUp() {
        previousEvents = eventsField.get(controller)
        eventsField.set(controller, null)
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null)
    }

    @After fun tearDown() {
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null)
        eventsField.set(controller, previousEvents)
    }

    @Test fun disconnectedCancellationPropagatesInsteadOfBeingSwallowed() {
        val cancelled = CancellationException("Subscriber cancelled")
        controller.installConnectionEvents(object : BluetoothController.ConnectionEvents {
            override fun hidDisconnected() { throw cancelled }
        })
        try {
            controller.fireDisconnected()
            fail("Cancellation must propagate")
        } catch (e: CancellationException) { assertSame(cancelled, e) }
    }

    @Test fun problemCancellationPropagatesInsteadOfBecomingALoggedSubscriberError() {
        val cancelled = CancellationException("Problem notification cancelled")
        controller.installConnectionEvents(object : BluetoothController.ConnectionEvents {
            override fun connectionProblem(message: String) { throw cancelled }
        })
        try {
            controller.fireProblem("unavailable")
            fail("Cancellation must propagate")
        } catch (e: CancellationException) { assertSame(cancelled, e) }
    }

    @Test fun ordinarySubscriberFailuresRemainIsolated() {
        controller.installConnectionEvents(object : BluetoothController.ConnectionEvents {
            override fun hidDisconnected() { throw IllegalStateException("Broken UI subscriber") }
            override fun connectionProblem(message: String) { throw IllegalStateException("Broken notification subscriber") }
        })
        controller.fireDisconnected()
        controller.fireProblem("first")
    }

    @Test fun installConnectionEventsFiresImmediatelyAndRollsBackOnCancellation() {
        val hid = BluetoothHidDevice()
        val device = BluetoothDevice("AA:BB:CC:DD:EE:01")
        controller.setLinkStateForTest(hid = hid, host = device)
        val cancelled = CancellationException("Immediate notification cancelled")
        try {
            controller.installConnectionEvents(object : BluetoothController.ConnectionEvents {
                override fun hidConnected(hid: BluetoothHidDevice, device: BluetoothDevice) { throw cancelled }
            })
            fail("Cancellation must propagate")
        } catch (e: CancellationException) { assertSame(cancelled, e) }
        assertNull("Cancelled immediate notification must not leave events installed", eventsField.get(controller))

        var firedDevice: BluetoothDevice? = null
        var firedCount = 0
        val active = object : BluetoothController.ConnectionEvents {
            override fun hidConnected(hid: BluetoothHidDevice, device: BluetoothDevice) {
                firedDevice = device
                firedCount++
            }
        }
        controller.installConnectionEvents(active)
        controller.installConnectionEvents(active)
        assertSame(device, firedDevice)
        assertEquals(1, firedCount)
        assertSame(active, eventsField.get(controller))
    }
}
