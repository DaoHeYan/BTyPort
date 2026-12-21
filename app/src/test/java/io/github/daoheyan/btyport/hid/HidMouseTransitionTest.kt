package io.github.daoheyan.btyport.hid

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class HidMouseTransitionTest {
    private class Destination : HidReportSink {
        var epoch = 1
        val reports = Collections.synchronizedList(mutableListOf<Pair<Int, ByteArray>>())
        override fun send(reportId: Int, data: ByteArray) = error("Use captured destination")
        override fun captureSession(): HidReportSink {
            val captured = epoch
            return object : HidReportSink {
                override fun isCurrent() = captured == epoch
                override fun send(reportId: Int, data: ByteArray): Boolean {
                    reports += captured to data.copyOf()
                    return true
                }
            }
        }
        fun buttons() = reports.map { it.second[0].toInt() }
    }

    private suspend fun CoroutineScope.drain() {
        val parent = coroutineContext[Job]!!
        withTimeout(2000) {
            val self = coroutineContext[Job]
            while (true) {
                val active = parent.children.filter { it !== self && it.isActive }.toList()
                if (active.isEmpty()) break
                active.joinAll()
            }
        }
    }

    @Test fun movementUpWaitsForBusyPointerLockAfterAcceptedDown() = runBlocking {
        val sink = Destination()
        val sender = HidMouseSender(this, sink) { 100 }
        sender.update(0, 0, true, false, 0)
        drain()
        HidScope.PointerMutex.lock()
        try { sender.update(1, 0, false, false, 0) }
        finally { HidScope.PointerMutex.unlock() }
        drain()
        assertEquals(listOf(1, 0), sink.buttons())
    }

    @Test fun queuedDownAndMovementUpRetainAcceptanceOrder() = runBlocking {
        val sink = Destination()
        val sender = HidMouseSender(this, sink) { 100 }
        HidScope.PointerMutex.lock()
        try {
            sender.update(1, 0, true, false, 0)
            sender.update(2, 0, false, false, 0)
            sender.update(3, 0, true, false, 0)
            sender.update(4, 0, false, false, 0)
        } finally { HidScope.PointerMutex.unlock() }
        drain()
        assertEquals(listOf(1, 0, 1, 0), sink.buttons())
        assertEquals(listOf(1, 2, 3, 4), sink.reports.map { it.second[1].toInt() })
    }

    @Test fun buttonTransitionsBypassMovementThrottleButPureMovementStillPaces() = runBlocking {
        val sink = Destination()
        var time = 100L
        val sender = HidMouseSender(this, sink) { time }
        sender.update(1, 0, false, false, 0)
        drain()
        time = 101
        sender.update(2, 0, true, false, 0)
        time = 102
        sender.update(3, 0, false, false, 0)
        drain()
        time = 104 // 2ms: still throttled (14ms remaining before tail flush).
        sender.update(4, 0, false, false, 0)
        assertEquals(listOf(0, 1, 0), sink.buttons())
        time = 118 // 16ms: eligible pure movement sends accumulated dx (4 + 5 = 9).
        sender.update(5, 0, false, false, 0)
        drain()
        assertEquals(listOf(1, 2, 3, 9), sink.reports.map { it.second[1].toInt() })
    }

    @Test fun throttledAndBlockedMovesAccumulateWithoutAdvancingLastSendTime() = runBlocking {
        val sink = Destination()
        var time = 100L
        val sender = HidMouseSender(this, sink) { time }
        sender.update(1, 0, false, false, 0)
        drain()
        assertEquals(listOf(1), sink.reports.map { it.second[1].toInt() })

        // Lock contention: tryLock fails, deltas accumulate and lastSendTime does not advance.
        time = 120L
        HidScope.PointerMutex.lock()
        try {
            sender.update(10, -4, false, false, 0)
            // Yield briefly so the in-flight flush worker attempts tryLock() and fails.
            delay(5)
        } finally {
            HidScope.PointerMutex.unlock()
        }
        assertEquals(1, sink.reports.size)

        // Immediately (same timestamp, still eligible because lastSendTime stayed 100L) send next move.
        time = 121L
        sender.update(5, 6, false, false, 0)
        drain()
        assertEquals(2, sink.reports.size)
        assertEquals(15, sink.reports.last().second[1].toInt())
        assertEquals(2, sink.reports.last().second[2].toInt())
    }

    @Test fun throttledMoveTailFlushesAfterIntervalWithoutNewInput() = runBlocking {
        val sink = Destination()
        var time = 100L
        val sender = HidMouseSender(this, sink) { time }
        sender.update(1, 0, false, false, 0)
        drain()
        assertEquals(1, sink.reports.size)

        // Within 16ms throttle window: accumulates dx/dy and schedules a single tail flush.
        time = 105L
        sender.update(3, 2, false, false, 0)
        time = 110L
        sender.update(4, -1, false, false, 0)
        drain()

        assertEquals(2, sink.reports.size)
        assertEquals(7, sink.reports.last().second[1].toInt())
        assertEquals(1, sink.reports.last().second[2].toInt())
    }

    @Test fun highFrequencyContendedMovesDoNotOverflowQueue() = runBlocking {
        val sink = Destination()
        var time = 100L
        val sender = HidMouseSender(this, sink) { time }
        HidScope.PointerMutex.lock()
        try {
            repeat(200) {
                time += 20L
                sender.update(1, 0, false, false, 0)
            }
            // No reports emitted while mutex is held, and queue must not trigger resetImmediately().
            delay(10)
            assertTrue(sink.reports.isEmpty())
        } finally {
            HidScope.PointerMutex.unlock()
        }
        drain()
        assertTrue(sink.reports.isNotEmpty())
        assertEquals(200, sink.reports.sumOf { it.second[1].toInt() })
    }

    @Test fun clickFlushesPendingMovementBeforePress() = runBlocking {
        val sink = Destination()
        var time = 100L
        val sender = HidMouseSender(this, sink) { time }
        sender.update(1, 0, false, false, 0)
        drain()

        time = 105L // throttled move left pending
        sender.update(6, -3, false, false, 0)
        sender.click(left = true)
        drain()

        // Expected order: initial move(1,0), flushed pending move(6,-3,buttons=0), click press(1), click release(0).
        assertEquals(4, sink.reports.size)
        assertEquals(0, sink.reports[1].second[0].toInt())
        assertEquals(6, sink.reports[1].second[1].toInt())
        assertEquals(-3, sink.reports[1].second[2].toInt())
        assertEquals(1, sink.reports[2].second[0].toInt())
        assertEquals(0, sink.reports[2].second[1].toInt())
        assertEquals(0, sink.reports[3].second[0].toInt())
    }

    @Test fun largeMovementSplitsInto127ChunksAndWheelIsNotDuplicated() = runBlocking {
        val sink = Destination()
        val sender = HidMouseSender(this, sink) { 100L }
        sender.update(400, -300, false, false, 0)
        drain()
        assertTrue(sink.reports.size >= 4)
        assertEquals(400, sink.reports.sumOf { it.second[1].toInt() })
        assertEquals(-300, sink.reports.sumOf { it.second[2].toInt() })
        assertTrue(sink.reports.all { it.second[0].toInt() == 0 && it.second[3].toInt() == 0 })

        sink.reports.clear()
        sender.update(250, 0, false, false, 2)
        drain()
        assertEquals(250, sink.reports.sumOf { it.second[1].toInt() })
        assertEquals(2, sink.reports.sumOf { it.second[3].toInt() })
        assertEquals(0, sink.reports.last().second[3].toInt())
    }

    @Test fun scrollFineAndResetNeverEmitStaleButtonDown() = runBlocking {
        val sink = Destination()
        val sender = HidMouseSender(this, sink) { 100L }
        repeat(100) {
            sink.reports.clear()
            sender.update(0, 0, true, false, 0)
            drain()
            sink.reports.clear()
            val scrollJob = launch(Dispatchers.Default) { sender.scrollFine(120, 0) }
            val resetJob = launch(Dispatchers.Default) { sender.resetImmediately() }
            joinAll(scrollJob, resetJob)
            drain()
            val resetIndex = sink.reports.indexOfFirst { it.second[0] == 0.toByte() && it.second[3] == 0.toByte() }
            assertTrue("Expected reset report", resetIndex >= 0)
            assertTrue(
                "No report after reset may re-assert button down",
                sink.reports.drop(resetIndex).all { it.second[0] == 0.toByte() },
            )
        }
    }

    @Test fun releasingEitherButtonWhileMovingIsNeverThrottled() = runBlocking {
        val sink = Destination()
        val sender = HidMouseSender(this, sink) { 100 }
        sender.update(1, 0, true, true, 0)
        sender.update(1, 0, false, true, 0)
        sender.update(1, 0, false, false, 0)
        drain()
        assertEquals(listOf(3, 2, 0), sink.buttons())
    }

    @Test fun resetRejectsOldQueuedTransitionsAndFreshMovementWorksImmediately() = runBlocking {
        val sink = Destination()
        val sender = HidMouseSender(this, sink) { 100 }
        HidScope.PointerMutex.lock()
        try {
            sender.update(1, 0, true, false, 0)
            sender.update(2, 0, false, false, 0)
            sender.resetImmediately()
            sink.epoch++
        } finally { HidScope.PointerMutex.unlock() }
        drain()
        assertEquals(listOf(0), sink.buttons())
        assertEquals(1, sink.reports.single().first)
        sender.update(3, 0, false, false, 0)
        drain()
        assertEquals(2, sink.reports.last().first)
        assertEquals(3, sink.reports.last().second[1].toInt())
    }

    @Test fun sameAddressReplacementDropsQueuedOldDownAndUp() = runBlocking {
        val sink = Destination()
        val sender = HidMouseSender(this, sink) { 100 }
        HidScope.PointerMutex.lock()
        try {
            sender.update(1, 0, true, false, 0)
            sender.update(2, 0, false, false, 0)
            sink.epoch++
        } finally { HidScope.PointerMutex.unlock() }
        drain()
        assertTrue(sink.reports.isEmpty())
    }
}
