package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.reports.PtpContact
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class HidPointerOwnershipTest {
    private class DestinationSink : HidReportSink {
        @Volatile var host = "A"
        @Volatile var epoch = 1L
        val reports = Collections.synchronizedList(mutableListOf<Triple<String, Int, ByteArray>>())
        override fun send(reportId: Int, data: ByteArray): Boolean = error("Use captured destination")
        override fun captureSession(): HidReportSink {
            val address = host
            val generation = epoch
            return object : HidReportSink {
                override fun isCurrent(): Boolean = host == address && epoch == generation
                override fun send(reportId: Int, data: ByteArray): Boolean {
                    if (!isCurrent()) return false
                    reports += Triple(address, reportId, data.copyOf())
                    return true
                }
            }
        }
    }

    private suspend fun CoroutineScope.awaitCommands() {
        // Capture the caller's children before entering withTimeout's own child scope,
        // and loop so tail-flush follow-up jobs are awaited too.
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

    @Test fun mouseQueuedPressCannotRunAfterReset() = runBlocking {
        val sink = DestinationSink()
        val sender = HidMouseSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            sender.update(0, 0, true, false, 0, 0)
            sender.resetImmediately()
            sink.host = "B"
            sink.epoch++
        } finally { HidScope.PointerMutex.unlock() }
        awaitCommands()
        assertEquals(1, sink.reports.size)
        assertEquals("A", sink.reports.single().first)
        assertTrue(sink.reports.single().third.all { it == 0.toByte() })
        sender.update(0, 0, true, false, 0, 0)
        awaitCommands()
        assertEquals("B", sink.reports.last().first)
        assertEquals(1, sink.reports.last().third[0].toInt())
    }

    @Test fun mouseWorkCannotRedirectToReplacementSessionWithSameAddress() = runBlocking {
        val sink = DestinationSink()
        val sender = HidMouseSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            sender.click(true)
            sink.epoch++ // A disconnects and reconnects; address alone cannot reject old input.
        } finally { HidScope.PointerMutex.unlock() }
        awaitCommands()
        assertTrue(sink.reports.isEmpty())
    }

    @Test fun disposableMovementDoesNotWaitBehindAQueuedClick() = runBlocking {
        val sink = DestinationSink()
        val sender = HidMouseSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            sender.click(true)
            val click = coroutineContext[Job]!!.children.single()
            sender.update(12, 0, false, false, 0, 0)
            val movement = coroutineContext[Job]!!.children.firstOrNull { it !== click }
            if (movement != null) withTimeout(2000) { movement.join() }
            assertTrue(sink.reports.isEmpty())
        } finally { HidScope.PointerMutex.unlock() }
        awaitCommands()
        assertEquals(3, sink.reports.size)
        assertEquals(12, sink.reports.sumOf { it.third[1].toInt() })
        assertEquals(1, sink.reports.count { it.third[0].toInt() == 1 && it.third[1].toInt() == 0 })
        assertEquals(1, sink.reports.count { it.third[0].toInt() == 0 && it.third[1].toInt() == 0 })
        assertEquals(1, sink.reports.count { it.third[0].toInt() == 0 && it.third[1].toInt() == 12 })
    }

    @Test fun mouseResetDuringClickCancelsDelayedReleaseAndQueuedSecondClick() = runBlocking {
        val sink = DestinationSink()
        val sender = HidMouseSender(this, sink)
        sender.click(true)
        withTimeout(2000) { while (sink.reports.isEmpty()) delay(1) }
        sender.click(true)
        sender.resetImmediately()
        sink.host = "B"
        sink.epoch++
        awaitCommands()
        assertEquals(2, sink.reports.size)
        assertTrue(sink.reports.last().third.all { it == 0.toByte() })
        assertTrue(sink.reports.none { it.first == "B" })
    }

    @Test fun touchpadResetDropsQueuedContactAndFreshFrameWorks() = runBlocking {
        val sink = DestinationSink()
        val sender = HidTouchpadSender(this, sink)
        HidScope.PointerMutex.lock()
        try {
            sender.frame(listOf(PtpContact(1, 100, 100, true)), button = true)
            sender.resetImmediately()
            sink.host = "B"
            sink.epoch++
        } finally { HidScope.PointerMutex.unlock() }
        awaitCommands()
        assertEquals(1, sink.reports.size)
        assertTrue(sink.reports.single().third.all { it == 0.toByte() })
        sender.frame(listOf(PtpContact(2, 50, 50, true)), button = false)
        awaitCommands()
        assertEquals("B", sink.reports.last().first)
        assertEquals(3, sink.reports.last().third[0].toInt())
    }

    @Test fun consumerQueuedPressCannotRunAfterReset() = runBlocking {
        val sink = DestinationSink()
        val sender = HidConsumerSender(this, sink)
        HidScope.ConsumerMutex.lock()
        try {
            sender.press(0xE9)
            sender.resetImmediately()
            sink.host = "B"
            sink.epoch++
        } finally { HidScope.ConsumerMutex.unlock() }
        awaitCommands()
        assertEquals(1, sink.reports.size)
        assertTrue(sink.reports.single().third.all { it == 0.toByte() })
    }
}
