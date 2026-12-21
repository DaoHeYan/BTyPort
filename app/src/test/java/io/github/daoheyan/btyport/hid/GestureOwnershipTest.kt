package io.github.daoheyan.btyport.hid

import android.view.MotionEvent
import android.view.View
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class GestureOwnershipTest {
    private class Destination : HidReportSink {
        var epoch = 1
        val reports = Collections.synchronizedList(mutableListOf<Pair<Int, ByteArray>>())
        override fun send(reportId: Int, data: ByteArray) = error("Capture first")
        override fun captureSession(): HidReportSink {
            val owner = epoch
            return object : HidReportSink {
                override fun isCurrent() = owner == epoch
                override fun send(reportId: Int, data: ByteArray): Boolean {
                    reports += owner to data.copyOf(); return true
                }
            }
        }
    }
    private suspend fun CoroutineScope.drain() {
        val owner = coroutineContext[Job]!!
        withTimeout(2000) {
            val waiting = currentCoroutineContext()[Job]
            while (owner.children.any { it != waiting }) {
                owner.children.filter { it != waiting }.toList().joinAll()
            }
        }
    }
    private fun handler(mouse: MouseSink, scope: CoroutineScope) = TouchPadGestureHandler(
        mouse, { true }, scope, TouchPadGestureHandler.Config(doubleTapMaxIntervalMs = 30)
    )

    @Test fun pendingClickCannotRepressAfterSenderReset() = runBlocking {
        val sink = Destination(); val sender = HidMouseSender(this, sink)
        val gestures = handler(sender, this)
        gestures.scheduleDeferredFirstClick(); sender.resetImmediately(); drain()
        assertEquals(listOf(0), sink.reports.map { it.second[0].toInt() })
    }
    @Test fun pendingClickCannotMoveToReplacementHost() = runBlocking {
        val sink = Destination(); val sender = HidMouseSender(this, sink)
        handler(sender, this).scheduleDeferredFirstClick(); sink.epoch++; drain()
        assertTrue(sink.reports.isEmpty())
    }
    @Test fun explicitResetCancelsPendingClickAndFreshTapWorks() = runBlocking {
        val sink = Destination(); val sender = HidMouseSender(this, sink)
        val gestures = handler(sender, this)
        gestures.scheduleDeferredFirstClick(); gestures.reset(); drain()
        assertTrue(sink.reports.isEmpty())
        val view = View()
        gestures.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
        gestures.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f)); drain()
        assertEquals(listOf(1, 0), sink.reports.map { it.second[0].toInt() })
    }
    @Test fun routeSwitchDiscardsOldTimerInsteadOfUsingNewTransport() = runBlocking {
        val a = Destination(); val b = Destination(); var spp = false
        val routing = RoutingMouseSink(HidMouseSender(this, a), HidMouseSender(this, b), route = { if (spp) io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE else io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE })
        handler(routing, this).scheduleDeferredFirstClick(); spp = true; drain()
        assertTrue(a.reports.isEmpty()); assertTrue(b.reports.isEmpty())
    }
    @Test fun holdTimerCannotPressAfterReset() = runBlocking {
        val sink = Destination(); val sender = HidMouseSender(this, sink)
        val gestures = TouchPadGestureHandler(sender, { true }, this,
            TouchPadGestureHandler.Config(doubleTapMaxIntervalMs = 500, shortTapMaxMs = 80))
        val view = View()
        gestures.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
        gestures.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
        delay(10)
        gestures.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
        sender.resetImmediately(); drain()
        assertEquals(listOf(0), sink.reports.map { it.second[0].toInt() })
        assertFalse(gestures.isDragging)
    }
    @Test fun routingResetInvalidatesCapturedWork() = runBlocking {
        val sink = Destination(); val sender = HidMouseSender(this, sink)
        val routing = RoutingMouseSink(sender, sender, route = { io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE })
        val captured = routing.captureSession(); routing.reset(); captured.click(true); drain()
        assertTrue(sink.reports.isEmpty())
    }
    @Test fun gestureCleanupReleasesOriginalRouteWithoutSendingToReplacementRoute() = runBlocking {
        val a = Destination(); val b = Destination(); var spp = false
        val routing = RoutingMouseSink(HidMouseSender(this, a), HidMouseSender(this, b), route = { if (spp) io.github.daoheyan.btyport.input.InputRoutes.Pointer.SPP_MOUSE else io.github.daoheyan.btyport.input.InputRoutes.Pointer.HID_MOUSE })
        val captured = routing.captureSession()
        captured.update(0, 0, true, false, 0); drain()
        spp = true
        captured.releaseSession(); drain()
        assertEquals(listOf(1, 0), a.reports.map { it.second[0].toInt() })
        assertTrue(b.reports.isEmpty())
    }
    @Test fun gestureCleanupDoesNotReleaseReplacementHost() = runBlocking {
        val sink = Destination(); val sender = HidMouseSender(this, sink)
        val captured = sender.captureSession()
        captured.update(0, 0, true, false, 0); drain(); sink.epoch++
        captured.releaseSession(); drain()
        assertEquals(listOf(1), sink.reports.map { it.second[0].toInt() })
    }
}
