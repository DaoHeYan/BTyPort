package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.reports.PtpContact
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class HidPointerFailureTest {
    private fun sink(write: (Int, ByteArray) -> Boolean) = object : HidReportSink {
        override fun send(reportId: Int, data: ByteArray): Boolean = write(reportId, data)
    }

    private suspend fun assertFailure(
        sink: HidReportSink,
        original: Exception,
        command: (CoroutineScope, HidReportSink) -> Unit,
    ) {
        val failure = CompletableDeferred<Throwable>()
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner + CoroutineExceptionHandler { _, e -> failure.complete(e) })
        try {
            command(scope, sink)
            val actual = withTimeout(2000) { failure.await() }
            assertTrue(generateSequence(actual) { it.cause }.any { it === original })
            withTimeout(2000) { owner.children.toList().joinAll() }
            assertFalse("Pointer lock must be released", HidScope.PointerMutex.isLocked)
        } finally { owner.cancelAndJoin() }
    }

    @Test fun unknownMouseUpdateReachesCoroutineFailureBoundary() = runBlocking {
        val bug = IllegalStateException("Mouse transport bug")
        assertFailure(sink { _, _ -> throw bug }, bug) { scope, sink ->
            HidMouseSender(scope, sink).update(0, 0, true, false, 0, 0)
        }
    }

    @Test fun unknownTouchpadFailureReachesCoroutineFailureBoundary() = runBlocking {
        val bug = IllegalStateException("PTP transport bug")
        assertFailure(sink { _, _ -> throw bug }, bug) { scope, sink ->
            HidTouchpadSender(scope, sink).frame(listOf(PtpContact(1, 50, 50, true)), true)
        }
    }

    @Test fun unknownClickPressStillAttemptsReleaseWithoutHidingPrimaryFailure() = runBlocking {
        val bug = IllegalStateException("Press may already have reached host")
        val releaseBug = IllegalArgumentException("Release transport bug")
        var writes = 0
        assertFailure(sink { _, bytes ->
            writes++
            if (writes == 1) throw bug
            assertEquals(0, bytes[0].toInt())
            throw releaseBug
        }, bug) { scope, sink -> HidMouseSender(scope, sink).click(true) }
        assertEquals(2, writes)
        assertEquals(1, bug.suppressed.size)
        assertTrue(generateSequence(bug.suppressed.single()) { it.cause }.any { it === releaseBug })
    }

    @Test fun unknownReleaseFailureIsNotLoggedAsSuccessfulClick() = runBlocking {
        val bug = IllegalStateException("Release failed")
        var writes = 0
        assertFailure(sink { _, _ -> if (++writes == 2) throw bug else true }, bug) {
            scope, sink -> HidMouseSender(scope, sink).click(true)
        }
        assertEquals(2, writes)
    }

    @Test fun clickCancellationReleasesCapturedHostAndUnlocksPointer() = runBlocking {
        val pressed = CompletableDeferred<Unit>()
        val reports = mutableListOf<ByteArray>()
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner)
        try {
            HidMouseSender(scope, sink { _, bytes ->
                reports += bytes.copyOf()
                pressed.complete(Unit)
                true
            }).click(true)
            val command = owner.children.single()
            withTimeout(2000) { pressed.await() }
            command.cancelAndJoin()
            assertEquals(2, reports.size)
            assertEquals(0, reports.last()[0].toInt())
            assertFalse(HidScope.PointerMutex.isLocked)
        } finally { owner.cancelAndJoin() }
    }
}
