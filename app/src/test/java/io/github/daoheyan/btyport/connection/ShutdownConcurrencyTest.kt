package io.github.daoheyan.btyport.connection

import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Emergency shutdown runs on a bounded worker while Main may still (re)initialize receivers. */
class ShutdownConcurrencyTest {
    private class TrackingContext : ContextWrapper(null) {
        val active: MutableSet<BroadcastReceiver> = Collections.newSetFromMap(IdentityHashMap())
        val leaked = AtomicInteger()
        val unknownUnregisters = AtomicInteger()

        private fun trackRegister(receiver: BroadcastReceiver?): Intent? {
            // Widen the check-then-register window an unsynchronized caller would race through.
            Thread.yield()
            synchronized(active) { if (!active.add(receiver!!)) leaked.incrementAndGet() }
            return null
        }

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? =
            trackRegister(receiver)

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            flags: Int,
        ): Intent? = trackRegister(receiver)

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            broadcastPermission: String?,
            scheduler: Handler?,
        ): Intent? = trackRegister(receiver)

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            broadcastPermission: String?,
            scheduler: Handler?,
            flags: Int,
        ): Intent? = trackRegister(receiver)

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {
            val removed = synchronized(active) { active.remove(receiver) }
            if (!removed) {
                unknownUnregisters.incrementAndGet()
                throw IllegalArgumentException("Receiver not registered")
            }
        }
    }

    private val callback = object : BtSystemBroadcasts.Callback {
        override fun onSystemAclConnected(device: android.bluetooth.BluetoothDevice) = Unit
        override fun onBluetoothTurnedOff() = Unit
        override fun onBluetoothTurnedOn() = Unit
    }

    private fun runConcurrently(threads: Int, rounds: Int, work: (Int) -> Unit) {
        val barrier = CyclicBarrier(threads)
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(threads)
        repeat(threads) { index ->
            Thread {
                try {
                    barrier.await(5, TimeUnit.SECONDS)
                    repeat(rounds) { work(index) }
                } catch (t: Throwable) { failure.compareAndSet(null, t) }
                finally { done.countDown() }
            }.apply { isDaemon = true; start() }
        }
        assertTrue("Concurrent work did not finish", done.await(20, TimeUnit.SECONDS))
        failure.get()?.let { throw AssertionError("Concurrent call failed", it) }
    }

    @Test fun concurrentRegisterAndUnregisterNeverLeaksOrDoubleUnregisters() {
        val context = TrackingContext()
        val broadcasts = BtSystemBroadcasts(context, callback)
        runConcurrently(threads = 8, rounds = 500) { index ->
            if (index % 2 == 0) broadcasts.register() else broadcasts.unregister()
        }
        broadcasts.unregister()
        assertEquals("Two receivers were registered into one slot", 0, context.leaked.get())
        assertEquals("A receiver was unregistered twice", 0, context.unknownUnregisters.get())
        assertTrue("Final unregister left receivers registered", context.active.isEmpty())
    }

    private val controller = BluetoothController
    private fun field(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private var previousBroadcasts: Any? = null

    @Before fun start() {
        Handler.reset()
        previousBroadcasts = field("broadcasts").get(controller)
    }

    @After fun stop() {
        field("broadcasts").set(controller, previousBroadcasts)
        controller.invalidateHidCallbacks()
        controller.setLinkStateForTest(hid = null, host = null, pending = null, last = null, autoPair = true)
        controller.binder.markUnregistered()
        Handler.reset()
    }

    @Test fun concurrentShutdownCaptureAndReceiverRegistrationAreSafe() {
        val context = TrackingContext()
        val broadcasts = BtSystemBroadcasts(context, callback)
        field("broadcasts").set(controller, broadcasts)
        runConcurrently(threads = 6, rounds = 200) { index ->
            when (index % 3) {
                0 -> controller.prepareForShutdown()
                1 -> broadcasts.register()
                else -> {
                    controller.setLinkStateForTest(autoPair = true, pending = "AA:BB:CC:DD:EE:0$index")
                    controller.invalidateHidCallbacks()
                }
            }
        }
        controller.prepareForShutdown()
        assertFalse(controller.autoPairFlag)
        assertNull(controller.pendingConnectAddress)
        assertNull(controller.hidProxy)
        assertEquals(0, context.leaked.get())
        assertEquals(0, context.unknownUnregisters.get())
        assertTrue(context.active.isEmpty())
    }
}
