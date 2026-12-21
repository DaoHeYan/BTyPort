package io.github.daoheyan.btyport.hid

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.reports.PtpContact
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** Real Android events/dispatchers, recorded report boundary; does not inject host input. */
@RunWith(AndroidJUnit4::class)
class SenderDebtDeviceTest {
    private class Destination : HidReportSink {
        @Volatile var epoch = 1
        val reports = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        override fun send(reportId: Int, data: ByteArray): Boolean {
            reports += epoch to data.copyOf(); return true
        }
        override fun captureSession(): HidReportSink {
            val accepted = epoch
            return object : HidReportSink {
                override fun isCurrent() = accepted == epoch
                override fun send(reportId: Int, data: ByteArray): Boolean {
                    reports += accepted to data.copyOf(); return true
                }
            }
        }
    }
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun drain(scope: CoroutineScope) = runBlocking {
        withTimeout(5000) {
            while (scope.coroutineContext[Job]!!.children.any()) {
                scope.coroutineContext[Job]!!.children.toList().joinAll()
            }
        }
    }
    private fun tap(view: View, handler: TouchPadGestureHandler) {
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, time, action, 200f, 200f, 0)
            try { assertTrue(handler.onTouch(view, event)) } finally { event.recycle() }
        }
    }
    @Test fun realTapResetAndReplacementDiscardPendingClickThenFreshTapWorks() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val sink = Destination(); val sender = HidMouseSender(scope, sink)
        lateinit var handler: TouchPadGestureHandler
        lateinit var view: View
        try {
            main {
                view = View(instrumentation.targetContext).apply { layout(0, 0, 800, 800) }
                handler = TouchPadGestureHandler(sender, { true }, scope)
                tap(view, handler); sender.resetImmediately()
            }
            drain(scope); assertEquals(listOf(0), sink.reports.map { it.second[0].toInt() })
            main { tap(view, handler); sink.epoch++ }
            drain(scope); assertEquals(1, sink.reports.size)
            main { tap(view, handler) }; drain(scope)
            assertEquals(listOf(0, 1, 0), sink.reports.map { it.second[0].toInt() })
            assertEquals(listOf(1, 2, 2), sink.reports.map { it.first })
        } finally { main { handler.reset() }; scope.cancel() }
    }
    @Test fun realHoldAndEdgePanStopAfterReset() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val sink = Destination(); val sender = HidMouseSender(scope, sink)
        lateinit var handler: TouchPadGestureHandler
        lateinit var view: View
        try {
            main {
                view = View(instrumentation.targetContext).apply { layout(0, 0, 800, 800) }
                handler = TouchPadGestureHandler(sender, { true }, scope)
                tap(view, handler)
            }
            SystemClock.sleep(20)
            main {
                val event = MotionEvent.obtain(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, 200f, 200f, 0)
                try { handler.onTouch(view, event) } finally { event.recycle() }
                sender.resetImmediately()
            }
            drain(scope); assertFalse(handler.isDragging)
            assertEquals(listOf(0), sink.reports.map { it.second[0].toInt() })
            main {
                handler.reset(); handler.isDragging = true
                val down = MotionEvent.obtain(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, 10f, 400f, 0)
                val move = MotionEvent.obtain(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 9f, 400f, 0)
                try { handler.onTouch(view, down); handler.onTouch(view, move) }
                finally { down.recycle(); move.recycle() }
            }
            SystemClock.sleep(70)
            main { handler.reset(); sender.resetImmediately() }
            drain(scope)
            val count = sink.reports.size
            SystemClock.sleep(70)
            assertEquals(count, sink.reports.size)
            assertEquals(0, sink.reports.last().second[0].toInt())
        } finally { main { handler.reset() }; scope.cancel() }
    }
    @Test fun consumerInterleavingUsesLatestUsageOnAndroidDispatcher() {
        val scope = CoroutineScope(SupervisorJob())
        val sink = Destination(); val sender = HidConsumerSender(scope, sink)
        try {
            sender.press(0xE9); sender.press(0xEA); sender.release(0xE9); drain(scope)
            assertEquals(listOf(0xE9, 0xEA), sink.reports.map { it.second[0].toInt() and 255 })
            sender.release(0xEA); drain(scope)
            assertEquals(listOf(0xE9, 0xEA, 0, 0, 0), sink.reports.map { it.second[0].toInt() and 255 })
        } finally { scope.cancel() }
    }
    @Test fun ptpBusyPointerBoundsJobsAndPreservesLatestMoveBeforeUp() {
        val scope = CoroutineScope(SupervisorJob())
        val sink = Destination(); val sender = HidTouchpadSender(scope, sink)
        try {
            runBlocking { HidScope.PointerMutex.lock() }
            try {
                repeat(500) { sender.frame(listOf(PtpContact(1, it, 200, true)), false) }
                sender.frame(emptyList(), false)
                assertEquals(1, scope.coroutineContext[Job]!!.children.count())
            } finally { HidScope.PointerMutex.unlock() }
            drain(scope); assertEquals(3, sink.reports.size)
            val latest = sink.reports[1].second
            assertEquals(499, (latest[2].toInt() and 255) or ((latest[3].toInt() and 255) shl 8))
            assertTrue(sink.reports.last().second.all { it == 0.toByte() })
        } finally { scope.cancel() }
    }
    @Test fun cancelledCleanupStillConsumesQueueCapacityOnAndroidDispatcher() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val session = HidInputSession(Destination())
        val started = java.util.concurrent.atomic.AtomicInteger()
        val ready = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        val jobs = List(HidInputSession.MAX_PENDING_COMMANDS) {
            session.launch(scope, ordered = false) {
                if (started.incrementAndGet() == HidInputSession.MAX_PENDING_COMMANDS) ready.complete(Unit)
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { cleanup.await() } }
            }
        }
        try {
            withTimeout(5000) { ready.await() }
            session.reset { }
            assertTrue(session.launch(scope) { fail("Reused unfinished cleanup capacity") }.isCancelled)
        } finally { cleanup.complete(Unit) }
        withTimeout(5000) { jobs.joinAll() }
        val fresh = session.launch(scope) { }
        fresh.join(); assertFalse(fresh.isCancelled)
        scope.cancel()
    }
}
