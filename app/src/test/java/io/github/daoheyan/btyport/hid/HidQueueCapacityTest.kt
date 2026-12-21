package io.github.daoheyan.btyport.hid

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class HidQueueCapacityTest {
    private class Sink : HidReportSink {
        val reports = Collections.synchronizedList(mutableListOf<ByteArray>())
        override fun send(reportId: Int, data: ByteArray): Boolean { reports += data.copyOf(); return true }
    }
    private suspend fun CoroutineScope.drain() {
        val jobs = coroutineContext[Job]!!.children.toList()
        withTimeout(3000) { jobs.joinAll() }
    }
    @Test fun consumerOverloadReleasesInsteadOfDroppingOnlyUp() = runBlocking {
        val sink = Sink(); val sender = HidConsumerSender(this, sink)
        HidScope.ConsumerMutex.lock()
        try {
            repeat(HidInputSession.MAX_PENDING_COMMANDS) { sender.press(0xE9) }
            sender.release(0xE9)
        } finally { HidScope.ConsumerMutex.unlock() }
        drain(); assertEquals(1, sink.reports.size)
        assertTrue(sink.reports.single().all { it == 0.toByte() })
        sender.press(0xEA); sender.release(0xEA); drain()
        assertEquals(5, sink.reports.size)
    }
    @Test fun mouseOverloadInvalidatesCapturedGestureAndFreshClickWorks() = runBlocking {
        val sink = Sink(); val sender = HidMouseSender(this, sink)
        val captured = sender.captureSession()
        HidScope.PointerMutex.lock()
        try { repeat(HidInputSession.MAX_PENDING_COMMANDS + 1) { captured.click(true) } }
        finally { HidScope.PointerMutex.unlock() }
        drain(); assertEquals(1, sink.reports.size)
        assertFalse(captured.isCurrent())
        sender.click(true); drain()
        assertEquals(listOf(0, 1, 0), sink.reports.map { it[0].toInt() })
    }
    @Test fun cancelledCommandsReturnCapacityWithoutReset() = runBlocking {
        val sink = Sink(); var overloads = 0
        val session = HidInputSession(sink, onOverload = { overloads++ })
        val gate = CompletableDeferred<Unit>()
        val jobs = List(HidInputSession.MAX_PENDING_COMMANDS) { session.launch(this) { gate.await() } }
        assertTrue(session.launch(this) { fail("Rejected work ran") }.isCancelled)
        jobs.forEach { it.cancel() }; jobs.joinAll()
        var fresh = false
        session.launch(this) { fresh = true }.join()
        assertTrue(fresh); assertEquals(1, overloads)
    }
    @Test fun resetDoesNotReturnCapacityBeforeCancelledCleanupCompletes() = runBlocking {
        val session = HidInputSession(Sink())
        val allStarted = CompletableDeferred<Unit>()
        val cleanupGate = CompletableDeferred<Unit>()
        val started = java.util.concurrent.atomic.AtomicInteger()
        val jobs = List(HidInputSession.MAX_PENDING_COMMANDS) {
            session.launch(this, ordered = false) {
                if (started.incrementAndGet() == HidInputSession.MAX_PENDING_COMMANDS) allStarted.complete(Unit)
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { cleanupGate.await() } }
            }
        }
        withTimeout(3000) { allStarted.await() }
        session.reset { }
        try { assertTrue(session.launch(this) { fail("Cleanup capacity reused early") }.isCancelled) }
        finally { cleanupGate.complete(Unit) }
        withTimeout(3000) { jobs.joinAll() }
        val fresh = session.launch(this) { }
        fresh.join(); assertFalse(fresh.isCancelled)
    }
    @Test fun keyboardAdmissionRejectionClosesInputSessionBeforeLaterText() = runBlocking {
        val gate = io.github.daoheyan.btyport.input.InputSessionGate()
        val owner = gate.capture()
        val sender = HidKeyboardSender(this, Sink(), { io.github.daoheyan.btyport.input.InputMode.SPP }, { true })
        var notifications = 0
        var sent = 0
        val reject = { if (gate.fail(owner) != null) notifications++; Unit }
        HidScope.KeyboardMutex.lock()
        try {
            repeat(HidInputSession.MAX_PENDING_COMMANDS + 1) {
                sender.launchInput(onRejected = reject) {
                    HidScope.KeyboardMutex.lock()
                    try { if (gate.isCurrent(owner)) sent++ } finally { HidScope.KeyboardMutex.unlock() }
                }
            }
        } finally { HidScope.KeyboardMutex.unlock() }
        drain(); assertEquals(0, sent); assertEquals(1, notifications)
        assertFalse(gate.isCurrent(owner))
        sender.launchInput { if (gate.isCurrent(owner)) sent++ }.join()
        assertEquals(0, sent)
        gate.reopen()
        val fresh = gate.capture()
        sender.launchInput { if (gate.isCurrent(fresh)) sent++ }.join()
        assertEquals(1, sent)
    }
}
