package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.hid.HidInputSession
import io.github.daoheyan.btyport.hid.HidReportSink
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PendingTextBatchTest {
    @Test fun queuedUnicodeAppendsKeepTheFirstDeadline() {
        val batch = PendingTextBatch("peer-1", "a", 100)
        assertTrue(batch.append("peer-1", "中🙂"))
        assertEquals("a中🙂" to 15_000L, batch.take(15_100))
        assertFalse(batch.append("peer-1", "late"))
        try { batch.take(15_101); fail("A frozen batch cannot be replayed") }
        catch (_: IllegalStateException) { }
    }

    @Test fun destinationNewlineAndUtf8CapacityCannotBeMerged() {
        val batch = PendingTextBatch("peer-1", "a".repeat(PendingTextBatch.MAX_BYTES - 3), 0)
        assertFalse(batch.append("peer-2", "a"))
        assertFalse(batch.append("peer-1", "\n"))
        assertFalse(batch.append("peer-1", "🙂"))
        assertTrue(batch.append("peer-1", "中"))
        assertFalse(batch.append("peer-1", "a"))
        assertEquals(PendingTextBatch.MAX_BYTES, batch.take(0).first.toByteArray().size)
    }

    @Test fun anExpiredBatchDoesNotGetAnotherTimeoutWhenAppended() {
        val batch = PendingTextBatch("same-address-old-generation", "a", 0)
        assertFalse(batch.append("same-address-new-generation", "b"))
        assertTrue(batch.append("same-address-old-generation", "b"))
        assertEquals("ab" to 0L, batch.take(30_001))
    }

    private val sink = object : HidReportSink {
        override fun send(reportId: Int, data: ByteArray) = true
    }

    @Test fun onlyUnstartedTailCanGrowWhileThePreviousReceiptWaits() = runBlocking {
        val session = HidInputSession(sink)
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val first = session.launch(this) { started.complete(Unit); receipt.await() }
        withTimeout(2000) { started.await() }
        val batch = PendingTextBatch("owner", "b", 0)
        val result = CompletableDeferred<String>()
        val queued = session.launch(this) { result.complete(batch.take(0).first) }
        assertTrue(session.appendIfTail(queued) { batch.append("owner", "c") })
        assertFalse(result.isCompleted)
        receipt.complete(Unit)
        withTimeout(2000) { joinAll(first, queued) }
        assertEquals("bc", result.await())
        assertFalse(session.appendIfTail(queued) { fail("Completed entry was mutated"); true })
    }

    @Test fun aPhysicalKeyIsABarrierEvenWhenTheTextHasNotStarted() = runBlocking {
        val session = HidInputSession(sink)
        val gate = CompletableDeferred<Unit>()
        val first = session.launch(this) { gate.await() }
        val batch = PendingTextBatch("owner", "b", 0)
        val text = session.launch(this) { batch.take(0) }
        val physical = session.launch(this) { }
        assertFalse(session.appendIfTail(text) { fail("Append overtook a physical key"); true })
        gate.complete(Unit)
        withTimeout(2000) { joinAll(first, text, physical) }
    }

    @Test fun resetRejectsAppendAndDoesNotSendTheQueuedText() = runBlocking {
        val session = HidInputSession(sink)
        val started = CompletableDeferred<Unit>()
        val first = session.launch(this) { started.complete(Unit); awaitCancellation() }
        withTimeout(2000) { started.await() }
        val text = session.launch(this) { fail("Old queued text ran after reset") }
        session.reset { }
        assertFalse(session.appendIfTail(text) { fail("Reset entry was mutated"); true })
        withTimeout(2000) { joinAll(first, text) }
    }
}
