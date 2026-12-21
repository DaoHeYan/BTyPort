package io.github.daoheyan.btyport.connection

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Level-2 HID state machines share one monitor, so nesting them in either order cannot deadlock. */
class HidStateLockTest {
    private val controller = BluetoothController

    private fun lockOf(target: Any, ownerField: String): Any {
        val owner = target.javaClass.getDeclaredField(ownerField).apply { isAccessible = true }.get(target)
        return owner.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(owner)
    }

    @Test fun productionStateMachinesUseTheSharedHidStateLock() {
        val reconnect = controller.javaClass.getDeclaredField("reconnect").apply { isAccessible = true }.get(controller)
        assertSame(controller.hidStateLock, lockOf(controller, "hidCallbackOwners"))
        assertSame(controller.hidStateLock, lockOf(controller, "profileRequestOwners"))
        assertSame(controller.hidStateLock, lockOf(reconnect, "recoveryOwners"))
        assertSame(controller.hidStateLock, lockOf(controller.binder, "recovery"))
    }

    @Test fun oppositeNestingOnTwoThreadsCompletesWithASharedLock() {
        val lock = Any()
        val first = SessionOwner(lock = lock)
        val second = SessionOwner(lock = lock)
        val firstEntered = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        // With separate monitors this is the classic A→B / B→A deadlock.
        val a = Thread {
            try {
                first.runCurrent {
                    firstEntered.countDown()
                    secondEntered.await(200, TimeUnit.MILLISECONDS)
                    second.runCurrent { }
                }
            } catch (t: Throwable) { failure.compareAndSet(null, t) }
        }
        val b = Thread {
            try {
                firstEntered.await(2, TimeUnit.SECONDS)
                second.runCurrent {
                    secondEntered.countDown()
                    first.runCurrent { }
                }
            } catch (t: Throwable) { failure.compareAndSet(null, t) }
        }
        listOf(a, b).forEach { it.isDaemon = true; it.start() }
        a.join(3_000)
        b.join(3_000)
        assertFalse("Opposite nesting deadlocked", a.isAlive || b.isAlive)
        failure.get()?.let { throw AssertionError(it) }
    }
}
