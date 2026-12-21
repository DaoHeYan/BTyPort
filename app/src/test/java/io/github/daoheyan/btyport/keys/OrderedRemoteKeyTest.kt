package io.github.daoheyan.btyport.keys

import android.view.MotionEvent
import android.view.View
import io.github.daoheyan.btyport.hid.*
import io.github.daoheyan.btyport.input.InputMode
import io.github.daoheyan.btyport.input.InputSessionGate
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class OrderedRemoteKeyTest {
    private class Destination : HidReportSink {
        var epoch = 0
        val frames = Collections.synchronizedList(mutableListOf<Pair<Int, ByteArray>>())
        val frameTimesNs = Collections.synchronizedList(mutableListOf<Long>())
        override fun send(reportId: Int, data: ByteArray): Boolean {
            frames += reportId to data.copyOf()
            frameTimesNs += System.nanoTime()
            return true
        }
        override fun captureSession(): HidReportSink {
            val original = epoch
            return object : HidReportSink {
                override fun isCurrent() = epoch == original
                override fun send(reportId: Int, data: ByteArray) = this@Destination.send(reportId, data)
            }
        }
    }
    private fun View.down() { dispatchTouchEvent(MotionEvent(MotionEvent.ACTION_DOWN, 1f, 1f)) }
    private fun View.up() { dispatchTouchEvent(MotionEvent(MotionEvent.ACTION_UP, 1f, 1f)) }

    @Test fun consumerDownUpStayBetweenTextAndFreshTextEvenWhenModeChanges() = verifyOrder(ptp = false)
    @Test fun ptpKeyboardDownUpStayInOriginalFifoWithoutNestedQueueDeadlock() = verifyOrder(ptp = true)
    private fun verifyOrder(ptp: Boolean) = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val consumer = HidConsumerSender(this, destination)
        val gate = InputSessionGate()
        keyboard.setInputAdmission(gate::captureNavigationPermit)
        var mode = ptp
        val view = View()
        KeyButtonBinder.bindRemoteKey(view, 0x29, 0, 0x226, keyboard, consumer,
            isPtp = { mode }, onPress = gate::advanceForNavigation, ordered = true)
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        keyboard.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        view.down(); mode = !ptp; view.up()
        var fresh = false
        keyboard.launchInput {
            assertTrue(destination.frames.isNotEmpty())
            assertTrue(destination.frames.all { it.first == if (ptp) 8 else 3 })
            assertTrue(destination.frames.last().second.all { it == 0.toByte() })
            fresh = true
        }
        assertTrue(destination.frames.isEmpty())
        receipt.complete(Unit)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertTrue(fresh)
    }

    @Test fun sppTapIsOrderedAndUpCannotEmitHidRelease() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val consumer = HidConsumerSender(this, destination)
        var calls = 0
        val view = View()
        KeyButtonBinder.bindRemoteKey(view, 0x2c, 0, 0xcd, keyboard, consumer, { false },
            sppKey = "play_pause", ordered = true, captureSppSend = { { calls++; true } })
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        keyboard.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        view.down(); view.up()
        keyboard.launchInput { assertEquals(1, calls); assertTrue(destination.frames.isEmpty()) }
        assertEquals(0, calls)
        receipt.complete(Unit)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
    }

    @Test fun textFailureStopsQueuedRemoteActionAndItsDependentText() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val consumer = HidConsumerSender(this, destination)
        val gate = InputSessionGate()
        keyboard.setInputAdmission(gate::captureNavigationPermit)
        val original = gate.capture()
        var media = false
        val view = View()
        KeyButtonBinder.bindRemoteKey(view, 0x2c, 0, 0xcd, keyboard, consumer, { false },
            sppKey = "play_pause", ordered = true, onPress = gate::advanceForNavigation,
            captureSppSend = { { media = true; true } })
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        keyboard.launchInput { started.complete(Unit); receipt.await(); gate.fail(original) }
        started.await()
        view.down(); view.up()
        var fresh = false
        keyboard.launchInput { fresh = true }
        receipt.complete(Unit)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertFalse(media); assertFalse(fresh); assertTrue(destination.frames.isEmpty())
    }

    @Test fun replacedHostRejectsQueuedMediaAndUp() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val consumer = HidConsumerSender(this, destination)
        var media = false
        val view = View()
        KeyButtonBinder.bindRemoteKey(view, 0x2c, 0, 0xcd, keyboard, consumer, { false },
            sppKey = "play_pause", ordered = true, captureSppSend = { { media = true; true } })
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        keyboard.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        view.down(); destination.epoch++; view.up()
        receipt.complete(Unit)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertFalse(media); assertTrue(destination.frames.isEmpty())
    }

    @Test fun quickTapOnDelayedButtonUsesTapHoldAndIgnoresSecondFingerPointerUp() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.BIG5 }, { true })
        val consumer = HidConsumerSender(this, destination)

        // 1. bindHoldWithDelay quick tap (< 50ms) uses tapKey (50ms hold between press and release).
        val delayedView = View()
        KeyButtonBinder.bindHoldWithDelay(delayedView, 0x29, keyboard, pressDelayMs = 50L)
        delayedView.down()
        assertEquals(1, delayedView.pendingCallbackCount())
        delayedView.up()
        // Wait for tapKey's 50ms hold coroutine to send press + 3 idempotent release reports.
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertEquals(0, delayedView.pendingCallbackCount())
        assertEquals(4, destination.frames.size)
        assertTrue("Expected non-zero press report first", destination.frames[0].second.any { it != 0.toByte() })
        assertTrue("Expected all-zero release reports afterwards", destination.frames.drop(1).all { frame -> frame.second.all { it == 0.toByte() } })
        val holdNs = destination.frameTimesNs[1] - destination.frameTimesNs[0]
        assertTrue("Expected tapKey hold interval >= 30ms instead of 0ms, was ${holdNs / 1_000_000}ms",
            holdNs >= 30_000_000L)

        // 2. Second finger ACTION_POINTER_UP must not release held key on bindHold or bindRemoteKey.
        destination.frames.clear()
        destination.frameTimesNs.clear()
        val holdView = View()
        KeyButtonBinder.bindHold(holdView, 0x06, keyboard, modifierProvider = { 0x01 })
        holdView.dispatchTouchEvent(MotionEvent(MotionEvent.ACTION_DOWN, 0, intArrayOf(0), floatArrayOf(1f), floatArrayOf(1f)))
        holdView.dispatchTouchEvent(MotionEvent(MotionEvent.ACTION_POINTER_UP, 1, intArrayOf(0, 1), floatArrayOf(1f, 2f), floatArrayOf(1f, 2f)))
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertEquals("Secondary pointer up must not release bindHold key", 1, destination.frames.size)
        holdView.dispatchTouchEvent(MotionEvent(MotionEvent.ACTION_UP, 0, intArrayOf(0), floatArrayOf(1f), floatArrayOf(1f)))
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertEquals(4, destination.frames.size)

        destination.frames.clear()
        destination.frameTimesNs.clear()
        val remoteView = View()
        KeyButtonBinder.bindRemoteKey(remoteView, 0x29, 0, 0x226, keyboard, consumer, isPtp = { false })
        remoteView.dispatchTouchEvent(MotionEvent(MotionEvent.ACTION_DOWN, 0, intArrayOf(0), floatArrayOf(1f), floatArrayOf(1f)))
        remoteView.dispatchTouchEvent(MotionEvent(MotionEvent.ACTION_POINTER_UP, 1, intArrayOf(0, 1), floatArrayOf(1f, 2f), floatArrayOf(1f, 2f)))
        withTimeout(2_000) { consumer.awaitInputIdle() }
        assertEquals("Secondary pointer up must not release bindRemoteKey", 1, destination.frames.size)
        remoteView.dispatchTouchEvent(MotionEvent(MotionEvent.ACTION_UP, 0, intArrayOf(0), floatArrayOf(1f), floatArrayOf(1f)))
        withTimeout(2_000) { consumer.awaitInputIdle() }
        assertEquals(4, destination.frames.size)
    }

    @Test fun fullKeyboardQueueStillReleasesOrderedConsumerKey() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val consumer = HidConsumerSender(this, destination)
        val view = View()
        KeyButtonBinder.bindRemoteKey(view, 0x29, 0, 0x226, keyboard, consumer,
            isPtp = { false }, ordered = true)

        // Press runs and actually presses the Consumer key before the keyboard queue fills up.
        view.down()
        withTimeout(2_000) { keyboard.awaitInputIdle(); consumer.awaitInputIdle() }
        assertEquals(1, destination.frames.count { it.first == 3 && it.second.any { b -> b != 0.toByte() } })

        HidScope.KeyboardMutex.lock()
        try {
            repeat(HidInputSession.MAX_PENDING_COMMANDS) {
                keyboard.launchInput { HidScope.KeyboardMutex.lock(); HidScope.KeyboardMutex.unlock() }
            }
            view.up()
        } finally {
            HidScope.KeyboardMutex.unlock()
        }
        withTimeout(2_000) { keyboard.awaitInputIdle(); consumer.awaitInputIdle() }
        assertTrue(
            "Expected consumer all-zero release report even when keyboard queue was full",
            destination.frames.any { it.first == 3 && it.second.all { b -> b == 0.toByte() } },
        )
    }

    @Test fun fullKeyboardQueueDoesNotEmitConsumerReleaseWhenOrderedSppKeySucceeded() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val consumer = HidConsumerSender(this, destination)
        var sppCalls = 0
        val view = View()
        KeyButtonBinder.bindRemoteKey(view, 0x2c, 0, 0xcd, keyboard, consumer,
            isPtp = { false }, sppKey = "play_pause", ordered = true,
            captureSppSend = { { sppCalls++; true } })

        view.down()
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertEquals(1, sppCalls)

        HidScope.KeyboardMutex.lock()
        try {
            repeat(HidInputSession.MAX_PENDING_COMMANDS) {
                keyboard.launchInput { HidScope.KeyboardMutex.lock(); HidScope.KeyboardMutex.unlock() }
            }
            view.up()
        } finally {
            HidScope.KeyboardMutex.unlock()
        }
        withTimeout(2_000) { keyboard.awaitInputIdle(); consumer.awaitInputIdle() }
        assertTrue("SPP tap must not emit Consumer report on rejected UP", destination.frames.none { it.first == 3 })
    }

    @Test fun keyboardResetDuringOrderedConsumerKeyStillReleasesConsumerKey() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val consumer = HidConsumerSender(this, destination)
        val view = View()
        KeyButtonBinder.bindRemoteKey(view, 0x29, 0, 0x226, keyboard, consumer,
            isPtp = { false }, ordered = true)

        view.down()
        withTimeout(2_000) { keyboard.awaitInputIdle(); consumer.awaitInputIdle() }
        assertEquals(1, destination.frames.count { it.first == 3 && it.second.any { b -> b != 0.toByte() } })

        // Reset keyboard alone; consumer is still current and must receive release on UP.
        keyboard.resetImmediately()
        view.up()
        withTimeout(2_000) { consumer.awaitInputIdle() }
        assertTrue(
            "Expected consumer all-zero release report after keyboard reset",
            destination.frames.any { it.first == 3 && it.second.all { b -> b == 0.toByte() } },
        )
    }

    @Test fun onRejectedBeforeDownDoesNotReleaseThenPress() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val consumer = HidConsumerSender(this, destination)
        val view = View()
        KeyButtonBinder.bindRemoteKey(view, 0x29, 0, 0x226, keyboard, consumer,
            isPtp = { false }, ordered = true)

        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        HidScope.KeyboardMutex.lock()
        try {
            // Blocker holds keyboard FIFO so queued DOWN cannot run yet.
            keyboard.launchInput { started.complete(Unit); gate.await() }
            started.await()
            view.down()
            // Fill remaining queue capacity so UP hits onRejected before DOWN executes.
            repeat(HidInputSession.MAX_PENDING_COMMANDS) {
                keyboard.launchInput { HidScope.KeyboardMutex.lock(); HidScope.KeyboardMutex.unlock() }
            }
            view.up()
        } finally {
            gate.complete(Unit)
            HidScope.KeyboardMutex.unlock()
        }
        withTimeout(2_000) { keyboard.awaitInputIdle(); consumer.awaitInputIdle() }
        val consumerFrames = destination.frames.filter { it.first == 3 }
        assertTrue(
            "Rejected UP before DOWN must never leave a non-zero consumer press after release",
            consumerFrames.none { frame -> frame.second.any { it != 0.toByte() } },
        )
    }
}
