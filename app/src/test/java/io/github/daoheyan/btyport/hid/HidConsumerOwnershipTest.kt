package io.github.daoheyan.btyport.hid

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class HidConsumerOwnershipTest {
    private class Sink : HidReportSink {
        var accepted = true
        var epoch = 1
        val usages = Collections.synchronizedList(mutableListOf<Int>())
        override fun send(reportId: Int, data: ByteArray): Boolean {
            usages += (data[0].toInt() and 255) or ((data[1].toInt() and 255) shl 8)
            return accepted
        }
        override fun captureSession(): HidReportSink {
            val owner = epoch
            return object : HidReportSink {
                override fun isCurrent() = epoch == owner
                override fun send(reportId: Int, data: ByteArray) = this@Sink.send(reportId, data)
            }
        }
    }
    private suspend fun CoroutineScope.drain() {
        val jobs = coroutineContext[Job]!!.children.toList()
        withTimeout(2000) { jobs.joinAll() }
    }
    @Test fun oldReleaseCannotClearNewUsage() = runBlocking {
        val sink = Sink(); val sender = HidConsumerSender(this, sink)
        sender.press(0xE9); sender.press(0xEA); sender.release(0xE9); drain()
        assertEquals(listOf(0xE9, 0xEA), sink.usages)
        sender.release(0xEA); drain()
        assertEquals(listOf(0xE9, 0xEA, 0, 0, 0), sink.usages)
    }
    @Test fun repeatedSameUsageHasOneOwnerAndDuplicateUpIsIgnored() = runBlocking {
        val sink = Sink(); val sender = HidConsumerSender(this, sink)
        sender.press(0xE9); sender.press(0xE9); sender.release(0xE9); sender.release(0xE9); drain()
        assertEquals(listOf(0xE9, 0xE9, 0, 0, 0), sink.usages)
    }
    @Test fun rejectedReplacementPreservesPreviousUsage() = runBlocking {
        val sink = Sink(); val sender = HidConsumerSender(this, sink)
        sender.press(0xE9); drain(); sink.accepted = false
        sender.press(0xEA); drain(); sink.accepted = true
        sender.release(0xEA); drain()
        assertEquals(listOf(0xE9, 0xEA), sink.usages)
        sender.release(0xE9); drain()
        assertEquals(listOf(0xE9, 0xEA, 0, 0, 0), sink.usages)
    }
    @Test fun allRejectedReleaseCanBeRetried() = runBlocking {
        val sink = Sink(); val sender = HidConsumerSender(this, sink)
        sender.press(0xE9); drain(); sink.accepted = false
        sender.release(0xE9); drain(); sink.accepted = true
        sender.release(0xE9); drain()
        assertEquals(listOf(0xE9, 0, 0, 0, 0, 0, 0), sink.usages)
    }
    @Test fun resetInvalidatesQueuedUsageAndAllowsFreshPress() = runBlocking {
        val sink = Sink(); val sender = HidConsumerSender(this, sink)
        HidScope.ConsumerMutex.lock()
        try { sender.press(0xE9); sender.release(0xE9); sender.resetImmediately(); sink.epoch++ }
        finally { HidScope.ConsumerMutex.unlock() }
        drain(); assertEquals(listOf(0), sink.usages)
        sender.press(0xEA); sender.release(0xEA); drain()
        assertEquals(listOf(0, 0xEA, 0, 0, 0), sink.usages)
    }
    @Test fun consumerCommandsDoNotStallBehindKeyboardMutex() = runBlocking {
        val sink = Sink(); val sender = HidConsumerSender(this, sink)
        HidScope.KeyboardMutex.lock()
        try {
            sender.press(0xE9)
            sender.release(0xE9)
            drain()
            assertEquals(listOf(0xE9, 0, 0, 0), sink.usages)
        } finally { HidScope.KeyboardMutex.unlock() }
    }
}
