package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.reports.PtpContact
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class HidTouchpadBackpressureTest {
    private class Sink : HidReportSink {
        var epoch = 1
        val reports = Collections.synchronizedList(mutableListOf<ByteArray>())
        override fun send(reportId: Int, data: ByteArray): Boolean { reports += data.copyOf(); return true }
        override fun captureSession(): HidReportSink {
            val owner = epoch
            return object : HidReportSink {
                override fun isCurrent() = owner == epoch
                override fun send(reportId: Int, data: ByteArray) = this@Sink.send(reportId, data)
            }
        }
    }
    private fun contact(x: Int, id: Int = 1, tip: Boolean = true) = listOf(PtpContact(id, x, 200, tip))
    private suspend fun CoroutineScope.drain() {
        val jobs = coroutineContext[Job]!!.children.toList()
        withTimeout(2000) { jobs.joinAll() }
    }
    @Test fun blockedPointerKeepsDownLatestMovementAndUpWithOneWorker() = runBlocking {
        val sink = Sink(); val sender = HidTouchpadSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            repeat(500) { sender.frame(contact(it), false) }
            sender.frame(emptyList(), false)
            assertEquals(1, coroutineContext[Job]!!.children.count())
            assertTrue(sink.reports.isEmpty())
        } finally { HidScope.PointerMutex.unlock() }
        drain()
        assertEquals(3, sink.reports.size)
        assertEquals(3, sink.reports[0][0].toInt())
        val latest = sink.reports[1]
        assertEquals(499, (latest[2].toInt() and 255) or ((latest[3].toInt() and 255) shl 8))
        assertTrue(sink.reports.last().all { it == 0.toByte() })
    }
    @Test fun contactTipIdAndButtonBoundariesStayOrdered() = runBlocking {
        val sink = Sink(); val sender = HidTouchpadSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            sender.frame(contact(1), false)
            sender.frame(contact(2), true)
            sender.frame(contact(3, tip = false), true)
            sender.frame(contact(4, id = 2), false)
            sender.frame(emptyList(), false)
        } finally { HidScope.PointerMutex.unlock() }
        drain()
        assertEquals(listOf(3, 3, 2, 3, 0), sink.reports.map { it[0].toInt() })
        assertEquals(listOf(0, 1, 1, 0, 0), sink.reports.map { it.last().toInt() })
    }
    @Test fun boundaryOverflowAbortsAndSuppressesHeldGestureUntilLift() = runBlocking {
        val sink = Sink(); val sender = HidTouchpadSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            repeat(HidTouchpadSender.MAX_PENDING_FRAMES + 1) { sender.frame(contact(it), it % 2 == 0) }
            repeat(500) { sender.frame(contact(1000), true) }
            assertEquals(1, sink.reports.size)
            assertTrue(sink.reports.single().all { it == 0.toByte() })
            sender.frame(emptyList(), false)
            sender.frame(contact(42), false)
            sender.frame(emptyList(), false)
        } finally { HidScope.PointerMutex.unlock() }
        drain()
        assertEquals(3, sink.reports.size)
        assertEquals(42, sink.reports[1][2].toInt())
    }
    @Test fun resetCancelsOldBatchAndFreshBatchDoesNotLoseItsFrames() = runBlocking {
        val sink = Sink(); val sender = HidTouchpadSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            sender.frame(contact(1), false); sender.resetImmediately(); sink.epoch++
            sender.frame(contact(42), false); sender.frame(emptyList(), false)
        } finally { HidScope.PointerMutex.unlock() }
        drain(); assertEquals(3, sink.reports.size)
        assertEquals(42, sink.reports[1][2].toInt())
    }
    @Test fun replacementHostDropsQueuedBatch() = runBlocking {
        val sink = Sink(); val sender = HidTouchpadSender(this, sink)
        HidScope.PointerMutex.lock()
        try { sender.frame(contact(1), false); sender.frame(emptyList(), false); sink.epoch++ }
        finally { HidScope.PointerMutex.unlock() }
        drain(); assertTrue(sink.reports.isEmpty())
    }
    @Test fun completedWorkerCanAcceptAnotherGesture() = runBlocking {
        val sink = Sink(); val sender = HidTouchpadSender(this, sink)
        repeat(2) { sender.frame(contact(it), false); sender.frame(emptyList(), false); drain() }
        assertEquals(4, sink.reports.size)
    }
    @Test fun freshHostBatchDoesNotJoinStaleHostBatch() = runBlocking {
        val sink = Sink(); val sender = HidTouchpadSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            sender.frame(contact(1), false); sink.epoch++
            sender.frame(contact(42), false); sender.frame(emptyList(), false)
        } finally { HidScope.PointerMutex.unlock() }
        drain(); assertEquals(2, sink.reports.size)
        assertEquals(42, sink.reports[0][2].toInt())
    }

    @Test fun capturedSessionAfterBoundaryOverflowClearsSuppressUntilLift() = runBlocking {
        val sink = Sink()
        val sender = HidTouchpadSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            val first = sender.captureSession()
            repeat(HidTouchpadSender.MAX_PENDING_FRAMES + 1) { i ->
                first.frame(contact(i), i % 2 == 0)
            }
            assertFalse("Overflow resets sender and retires old gesture session", first.isCurrent())
            assertEquals(1, sink.reports.size)
            assertTrue(sink.reports.single().all { it == 0.toByte() })

            // Old session lift is dropped because resetImmediately() invalidated its generation;
            // a brand-new gesture capturing a session must clear suppressUntilLift and succeed.
            first.frame(emptyList(), false)
            val next = sender.captureSession()
            assertTrue(next.isCurrent())
            next.frame(contact(77), false)
            next.frame(emptyList(), false)
        } finally { HidScope.PointerMutex.unlock() }
        drain()
        assertEquals(3, sink.reports.size)
        assertEquals(77, sink.reports[1][2].toInt())
    }
}
