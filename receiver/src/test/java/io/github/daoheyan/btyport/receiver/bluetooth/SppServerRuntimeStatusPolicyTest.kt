package io.github.daoheyan.btyport.receiver.bluetooth

import io.github.daoheyan.btyport.receiver.state.ReceiverConnectionStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SppServerRuntimeStatusPolicyTest {
    @Test
    fun suppressesListenerStatusOnlyWhenPeerSessionIsActiveOrPending() {
        assertTrue(
            SppServerRuntime.shouldSuppressListenerStatus(
                ReceiverConnectionStatus.LISTENING,
                hasActiveOrPendingPeer = true,
            ),
        )
        assertTrue(
            SppServerRuntime.shouldSuppressListenerStatus(
                ReceiverConnectionStatus.ERROR,
                hasActiveOrPendingPeer = true,
            ),
        )
        assertFalse(
            SppServerRuntime.shouldSuppressListenerStatus(
                ReceiverConnectionStatus.LISTENING,
                hasActiveOrPendingPeer = false,
            ),
        )
        assertFalse(
            SppServerRuntime.shouldSuppressListenerStatus(
                ReceiverConnectionStatus.ERROR,
                hasActiveOrPendingPeer = false,
            ),
        )
        assertFalse(
            SppServerRuntime.shouldSuppressListenerStatus(
                ReceiverConnectionStatus.NEEDS_PERMISSION,
                hasActiveOrPendingPeer = true,
            ),
        )
    }

    @Test
    fun restoresListeningOrDeferredErrorAfterSessionEnds() {
        assertEquals(
            ReceiverConnectionStatus.LISTENING,
            SppServerRuntime.resolvePostSessionStatus(
                listenerReady = true,
                lastListenerStatus = ReceiverConnectionStatus.LISTENING,
            ),
        )
        assertEquals(
            ReceiverConnectionStatus.ERROR,
            SppServerRuntime.resolvePostSessionStatus(
                listenerReady = false,
                lastListenerStatus = ReceiverConnectionStatus.ERROR,
            ),
        )
        assertNull(
            SppServerRuntime.resolvePostSessionStatus(
                listenerReady = false,
                lastListenerStatus = null,
            ),
        )
    }

    @Test
    fun prerequisiteFailureClearsDeferredListenerError() {
        assertTrue(SppServerRuntime.clearsDeferredListenerStatus(ReceiverConnectionStatus.NEEDS_BLUETOOTH))
        assertTrue(SppServerRuntime.clearsDeferredListenerStatus(ReceiverConnectionStatus.NEEDS_PERMISSION))
        assertTrue(SppServerRuntime.clearsDeferredListenerStatus(ReceiverConnectionStatus.NEEDS_INPUT_METHOD))
        assertTrue(SppServerRuntime.clearsDeferredListenerStatus(ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE))
        assertFalse(SppServerRuntime.clearsDeferredListenerStatus(ReceiverConnectionStatus.CONNECTED))
        assertFalse(SppServerRuntime.clearsDeferredListenerStatus(ReceiverConnectionStatus.HANDSHAKING))
    }

    @Test
    fun sessionPrerequisiteFailureLatchesAgainstConcurrentConnectedAndDeferredError() {
        val state = SppServerRuntime.StatusState()

        assertTrue(state.onListenerStatus(ReceiverConnectionStatus.LISTENING, hasActiveOrPendingPeer = false))
        assertTrue(state.onSessionStatus(ReceiverConnectionStatus.HANDSHAKING))
        assertFalse(state.onListenerStatus(ReceiverConnectionStatus.ERROR, hasActiveOrPendingPeer = true))
        assertTrue(state.onSessionStatus(ReceiverConnectionStatus.NEEDS_INPUT_METHOD))
        assertTrue(state.prerequisiteFailed)
        assertFalse(state.listenerReady)
        assertNull(state.lastListenerStatus)

        assertFalse(state.onSessionStatus(ReceiverConnectionStatus.CONNECTED))
        assertFalse(state.onListenerStatus(ReceiverConnectionStatus.LISTENING, hasActiveOrPendingPeer = false))
        assertFalse(state.onListenerStatus(ReceiverConnectionStatus.ERROR, hasActiveOrPendingPeer = false))
        assertFalse(state.onListenerStatus(ReceiverConnectionStatus.NEEDS_BLUETOOTH, hasActiveOrPendingPeer = false))
        assertNull(state.postSessionStatus())
    }

    @Test
    fun listenerPrerequisiteFailureLatchesAgainstConcurrentSessionConnected() {
        val state = SppServerRuntime.StatusState()

        assertTrue(state.onListenerStatus(ReceiverConnectionStatus.LISTENING, hasActiveOrPendingPeer = false))
        assertTrue(state.onSessionStatus(ReceiverConnectionStatus.HANDSHAKING))
        assertTrue(state.onListenerStatus(ReceiverConnectionStatus.NEEDS_PERMISSION, hasActiveOrPendingPeer = true))
        assertTrue(state.prerequisiteFailed)
        assertFalse(state.listenerReady)
        assertNull(state.lastListenerStatus)

        assertFalse(state.onSessionStatus(ReceiverConnectionStatus.CONNECTED))
        assertFalse(state.onSessionStatus(ReceiverConnectionStatus.NEEDS_BLUETOOTH))
        assertNull(state.postSessionStatus())
    }

    @Test
    fun scheduleSocketCloseDoesNotBlockCallerWhenOldCloseIsSlow() {
        val closeStarted = CountDownLatch(1)
        val allowCloseToFinish = CountDownLatch(1)
        val closeFinished = CountDownLatch(1)
        val closeThreadName = AtomicReference<String>()
        val callerThreadName = Thread.currentThread().name
        val closeExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-spp-close").apply { isDaemon = true }
        }
        try {
            SppServerRuntime.scheduleSocketClose(closeExecutor) {
                closeThreadName.set(Thread.currentThread().name)
                closeStarted.countDown()
                allowCloseToFinish.await(5, TimeUnit.SECONDS)
                closeFinished.countDown()
            }

            assertTrue(closeStarted.await(2, TimeUnit.SECONDS))
            assertEquals(1L, closeFinished.count)
            assertNotEquals(callerThreadName, closeThreadName.get())

            allowCloseToFinish.countDown()
            assertTrue(closeFinished.await(2, TimeUnit.SECONDS))
        } finally {
            allowCloseToFinish.countDown()
            closeExecutor.shutdownNow()
        }
    }
}
