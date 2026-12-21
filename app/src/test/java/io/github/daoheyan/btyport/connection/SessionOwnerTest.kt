package io.github.daoheyan.btyport.connection

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SessionOwnerTest {
    @Test fun shutdownCapturesResourcesOnlyAfterRunningCallbackAndRejectsLatePublication() {
        val owners = SessionOwner()
        val callbackOwner = owners.next()
        val entered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val shutdownStarted = CountDownLatch(1)
        val detached = CountDownLatch(1)
        val error = AtomicReference<Throwable>()
        var handle: String? = null
        var captured: String? = null
        val callback = Thread {
            try {
                owners.runIfCurrent(callbackOwner) {
                    entered.countDown()
                    check(releaseCallback.await(3, TimeUnit.SECONDS))
                    handle = "old-proxy"
                }
            } catch (t: Throwable) { error.set(t) }
        }
        val shutdown = Thread {
            try {
                shutdownStarted.countDown()
                owners.invalidate()
                captured = handle
                handle = null
                detached.countDown()
            } catch (t: Throwable) { error.set(t) }
        }
        callback.start()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            shutdown.start()
            assertTrue(shutdownStarted.await(3, TimeUnit.SECONDS))
            assertFalse("Shutdown must wait for the running guarded callback", detached.await(50, TimeUnit.MILLISECONDS))
            releaseCallback.countDown()
            assertTrue(detached.await(3, TimeUnit.SECONDS))
            assertEquals("old-proxy", captured)
            assertNull(handle)
            assertFalse(owners.runIfCurrent(callbackOwner) { handle = "late-old-proxy" })
            assertNull(handle)
            val newOwner = owners.next()
            assertTrue(owners.runIfCurrent(newOwner) { handle = "new-proxy" })
            assertEquals("new-proxy", handle)
        } finally {
            releaseCallback.countDown()
            callback.join(3_000)
            if (shutdown.state != Thread.State.NEW) shutdown.join(3_000)
        }
        assertNull(error.get())
        assertFalse(callback.isAlive)
        assertFalse(shutdown.isAlive)
    }

    @Test fun invalidatedRecoveryCannotPublishOrScheduleAgain() {
        val owner = SessionOwner()
        val recoveryA = owner.current()
        owner.invalidate() // Selecting B / disconnecting / changing registration.
        var published = false
        assertFalse(owner.runIfCurrent(recoveryA) { published = true })
        assertFalse(published)
        assertTrue(owner.runIfCurrent(owner.current()) { published = true })
        assertTrue(published)
    }

    @Test fun newSessionAndShutdownInvalidateEveryOlderOwner() {
        val owners = SessionOwner()
        val first = owners.next()
        assertTrue(owners.isCurrent(first))

        val second = owners.next()
        assertFalse(owners.isCurrent(first))
        assertTrue(owners.isCurrent(second))

        owners.invalidate()
        assertFalse(owners.isCurrent(second))
    }
}
