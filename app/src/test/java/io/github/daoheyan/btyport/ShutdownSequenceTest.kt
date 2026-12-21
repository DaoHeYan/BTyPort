package io.github.daoheyan.btyport

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ShutdownSequenceTest {
    private val events = mutableListOf<String>()
    private val finished = mutableListOf<Boolean>()

    @Before fun start() = Handler.reset()
    @After fun stop() = Handler.reset()

    private fun sequence(closeSpp: ((Boolean) -> Unit) -> Unit, hidReleased: Boolean = true) = ShutdownSequence(
        handler = Handler(Looper.getMainLooper()),
        scope = CoroutineScope(Dispatchers.Unconfined),
        timeoutMs = 2_000,
        closeSpp = closeSpp,
        cleanupHid = { events += "hid"; hidReleased },
        onFinished = { finished += it },
    )

    @Test fun hidCleanupFollowsSppCloseAndBothCleanReportRelease() {
        sequence({ onClosed -> events += "spp"; onClosed(true) }).start()
        assertEquals(listOf("spp", "hid"), events)
        assertEquals(listOf(true), finished)
        assertEquals("Completion cancels the deadline", 0, Handler.pendingCount())
    }

    @Test fun uncleanHidOrSppIsNotReportedAsReleased() {
        sequence({ it(true) }, hidReleased = false).start()
        sequence({ it(false) }).start()
        assertEquals(listOf(false, false), finished)
    }

    @Test fun deadlineStartsHidOnceButCompletionWaitsForTheActualSppReturn() {
        var onClosed: ((Boolean) -> Unit)? = null
        sequence({ onClosed = it }).start()
        Handler.advanceBy(1_999)
        assertTrue(events.isEmpty())
        Handler.advanceBy(1)
        assertEquals(listOf("hid"), events)
        assertTrue("A possibly blocked SPP close must not publish completion", finished.isEmpty())
        checkNotNull(onClosed)(true)
        checkNotNull(onClosed)(true)
        assertEquals("HID cleanup runs once", listOf("hid"), events)
        assertEquals("A late clean SPP cannot turn a deadline cleanup into a release", listOf(false), finished)
    }

    @Test fun sppStartFailureStillRunsHidButNeverClaimsCompletion() {
        sequence({ throw IllegalStateException("socket gone") }).start()
        assertEquals(listOf("hid"), events)
        Handler.advanceBy(10_000)
        assertEquals(listOf("hid"), events)
        assertTrue(finished.isEmpty())
    }
}
