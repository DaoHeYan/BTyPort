package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.input.InputMode
import io.github.daoheyan.btyport.input.InputSessionGate
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class KeyboardNavigationOrderingTest {
    @Test fun navigationWaitIsBoundedAndFailureStopsItsDependents() = runBlocking {
        val gate = InputSessionGate()
        val sink = Destination()
        val sender = HidKeyboardSender(this, sink, { InputMode.SPP }, { true })
        val original = gate.capture()
        val timedOut = CompletableDeferred<Unit>()
        sender.setInputAdmission(
            capture = gate::captureNavigationPermit,
            onTimeout = {
                val failure: () -> Unit = { gate.fail(original); timedOut.complete(Unit); Unit }
                failure
            },
        )
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        sender.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        gate.advanceForNavigation()
        var navigation = false
        sender.launchInput(queueWaitMs = 20) { navigation = true }
        var text = false
        sender.launchInput { text = true }
        withTimeout(2_000) { timedOut.await() }
        assertFalse(navigation)
        assertFalse(gate.isCurrent(gate.capture()))
        receipt.complete(Unit)
        withTimeout(2_000) { sender.awaitInputIdle() }
        assertFalse(text)
    }

    @Test fun minQueueWaitExtendsNavigationTimeoutDuringHealthyLongText() = runBlocking {
        val gate = InputSessionGate()
        val sink = Destination()
        val sender = HidKeyboardSender(this, sink, { InputMode.SPP }, { true })
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        sender.setInputAdmission(
            capture = gate::captureNavigationPermit,
            onTimeout = { { timedOut.set(true) } },
            minQueueWaitMs = { 500L },
        )
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        sender.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        gate.advanceForNavigation()
        var navigationRan = false
        // Base timeout is only 20ms, but minQueueWaitMs=500ms keeps it alive past 60ms.
        sender.launchInput(queueWaitMs = 20L) { navigationRan = true }
        delay(60L)
        assertFalse("Navigation must not time out while minQueueWaitMs covers long text", timedOut.get())
        receipt.complete(Unit)
        withTimeout(2_000) { sender.awaitInputIdle() }
        assertTrue(navigationRan)
        assertFalse(timedOut.get())
    }

    private class Destination : HidReportSink {
        var epoch = 0
        val reports = Collections.synchronizedList(mutableListOf<ByteArray>())
        override fun send(reportId: Int, data: ByteArray): Boolean { reports += data.copyOf(); return true }
        override fun captureSession(): HidReportSink {
            val original = epoch
            return object : HidReportSink {
                override fun isCurrent() = original == epoch
                override fun send(reportId: Int, data: ByteArray) = this@Destination.send(reportId, data)
            }
        }
    }

    private suspend fun CoroutineScope.drain() {
        val pending = coroutineContext[Job]!!.children.toList()
        withTimeout(2_000) { pending.joinAll() }
    }

    @Test fun textReceiptPrecedesOrderedDownUpAndFreshText() = runBlocking {
        val gate = InputSessionGate()
        val sink = Destination()
        val sender = HidKeyboardSender(this, sink, { InputMode.SPP }, { true })
        sender.setInputAdmission(gate::captureNavigationPermit)
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val text = sender.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        gate.advanceForNavigation()
        val gesture = sender.captureGesture()
        gesture { sender.pressKey(0x50); sender.releaseKey() }
        val after = sender.launchInput { assertEquals(listOf(0x50, 0, 0, 0), sink.reports.map { it[2].toInt() }) }
        delay(20)
        assertTrue(sink.reports.isEmpty())
        assertFalse(after.isCompleted)
        receipt.complete(Unit)
        text.join(); drain()
        assertTrue(after.isCompleted)
    }

    @Test fun failedTextStopsQueuedDownAndNewTextButAllowsOriginalRelease() = runBlocking {
        val gate = InputSessionGate()
        val sink = Destination()
        val sender = HidKeyboardSender(this, sink, { InputMode.SPP }, { true })
        sender.setInputAdmission(gate::captureNavigationPermit)
        val original = gate.capture()
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        sender.launchInput { started.complete(Unit); receipt.await(); gate.fail(original) }
        started.await()
        gate.advanceForNavigation()
        val gesture = sender.captureGesture()
        gesture { sender.pressKey(0x50); sender.releaseKey() }
        var sentFresh = false
        sender.launchInput { sentFresh = true }
        receipt.complete(Unit); drain()
        assertFalse(sentFresh)
        assertTrue(sink.reports.isNotEmpty())
        assertTrue(sink.reports.all { frame -> frame.all { it == 0.toByte() } })
        gate.reopen()
        sender.tapKey(0x4f); drain()
        assertTrue(sink.reports.any { it[2] == 0x4f.toByte() })
    }

    @Test fun releaseCannotAdoptReplacementHostAfterQueuedNavigation() = runBlocking {
        val sink = Destination()
        val sender = HidKeyboardSender(this, sink, { InputMode.SPP }, { true })
        val gate = InputSessionGate()
        sender.setInputAdmission(gate::captureNavigationPermit)
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        sender.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        val gesture = sender.captureGesture()
        gesture { sender.pressKey(0x50) }
        sink.epoch++
        gesture { sender.releaseKey() }
        receipt.complete(Unit); drain()
        assertTrue(sink.reports.isEmpty())
    }
}
