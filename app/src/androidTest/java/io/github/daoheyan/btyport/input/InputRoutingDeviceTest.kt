package io.github.daoheyan.btyport.input

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.databinding.ActivityMainBinding
import io.github.daoheyan.btyport.hid.*
import io.github.daoheyan.btyport.reports.PtpContact
import io.github.daoheyan.btyport.ui.JoystickPane
import io.github.daoheyan.btyport.ui.JoystickView
import io.github.daoheyan.btyport.ui.TouchPadBinder
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** Real View/MotionEvent/Handler tests; outputs are recorded, never sent to a host. */
@RunWith(AndroidJUnit4::class)
class InputRoutingDeviceTest {
    @Test fun remoteNavigationWaitsForTextAndKeepsCapturedConsumerOrKeyboardRoute() {
        for (ptp in listOf(false, true)) {
            val scope = CoroutineScope(SupervisorJob())
            try {
                val frames = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
                val sink = object : HidReportSink {
                    override fun send(reportId: Int, data: ByteArray): Boolean { frames += reportId to data.copyOf(); return true }
                }
                val keyboard = HidKeyboardSender(scope, sink, { InputMode.SPP }, { true })
                val consumer = HidConsumerSender(scope, sink)
                val gate = InputSessionGate()
                keyboard.setInputAdmission(gate::captureNavigationPermit)
                val receipt = CompletableDeferred<Unit>()
                val started = CompletableDeferred<Unit>()
                keyboard.launchInput { started.complete(Unit); receipt.await() }
                runBlocking { withTimeout(3_000) { started.await() } }
                var mode = ptp
                main {
                    val view = View(context())
                    io.github.daoheyan.btyport.keys.KeyButtonBinder.bindRemoteKey(view,
                        0x29, 0, 0x226, keyboard, consumer, { mode },
                        onPress = gate::advanceForNavigation, ordered = true)
                    touch(view, MotionEvent.ACTION_DOWN, 1f, 1f)
                    mode = !ptp
                    touch(view, MotionEvent.ACTION_UP, 1f, 1f)
                }
                val following = java.util.concurrent.atomic.AtomicBoolean()
                keyboard.launchInput {
                    assertTrue(frames.isNotEmpty())
                    assertTrue(frames.all { it.first == if (ptp) 8 else 3 })
                    assertTrue(frames.last().second.all { it == 0.toByte() })
                    following.set(true)
                }
                assertTrue(frames.isEmpty())
                receipt.complete(Unit)
                runBlocking { withTimeout(3_000) { keyboard.awaitInputIdle() } }
                assertTrue(following.get())
            } finally { scope.cancel() }
        }
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun context() = ContextThemeWrapper(instrumentation.targetContext, R.style.Theme_BTyPort)
    private fun touch(view: View, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(0, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    private fun await(condition: () -> Boolean) {
        val until = android.os.SystemClock.elapsedRealtime() + 3000
        while (!condition() && android.os.SystemClock.elapsedRealtime() < until) android.os.SystemClock.sleep(10)
        assertTrue("UI pointer worker did not reach the expected state", condition())
    }
    private class Mouse : MouseSink {
        val moves = CopyOnWriteArrayList<Pair<Int, Int>>()
        override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) { moves += dx to dy }
        override fun click(left: Boolean) { }
    }

    @Test fun joystickUsesSppAndRequiresANewGestureAfterRouteReplacement() {
        val scope = CoroutineScope(SupervisorJob())
        val keyboard = HidKeyboardSender(scope, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray) = true
        }, { InputMode.BIG5 }, { false })
        val hid = Mouse(); val spp = Mouse()
        var route = InputRoutes.Pointer.SPP_MOUSE
        val mouse = RoutingMouseSink(hid, spp, route = { route })
        lateinit var pane: JoystickPane
        var paneCreated = false
        lateinit var stick: JoystickView
        lateinit var toggle: Button
        try {
            main {
                val container = LinearLayout(context())
                pane = JoystickPane(container.context, keyboard, mouse,
                    isPointerAvailable = { route == InputRoutes.Pointer.HID_MOUSE || route == InputRoutes.Pointer.SPP_MOUSE })
                paneCreated = true
                pane.install(container)
                val layered = container.getChildAt(0) as ViewGroup
                stick = layered.getChildAt(0) as JoystickView
                toggle = layered.getChildAt(1) as Button
                stick.layout(0, 0, 200, 200)
                toggle.performClick()
                touch(stick, MotionEvent.ACTION_DOWN, 100f, 100f)
                touch(stick, MotionEvent.ACTION_MOVE, 140f, 100f)
            }
            await { spp.moves.any { it.first != 0 } }
            assertTrue(hid.moves.isEmpty())
            main { route = InputRoutes.Pointer.HID_MOUSE }
            await {
                var neutral = false
                main { neutral = stick.offsetX == 0f }
                neutral
            }
            main { touch(stick, MotionEvent.ACTION_MOVE, 150f, 100f) }
            assertTrue("An old MOVE must not adopt the HID route", hid.moves.isEmpty())
            main {
                touch(stick, MotionEvent.ACTION_DOWN, 100f, 100f)
                touch(stick, MotionEvent.ACTION_MOVE, 140f, 100f)
            }
            await { hid.moves.any { it.first != 0 } }
            main {
                route = InputRoutes.Pointer.HID_PTP
                pane.refreshAvailability()
                assertFalse(toggle.isEnabled)
                assertEquals(instrumentation.targetContext.getString(R.string.joystick_pointer_unavailable), toggle.text.toString())
                assertEquals(0f, stick.offsetX)
                assertTrue(toggle.contentDescription.contains("PTP"))
            }
        } finally { main { if (paneCreated) pane.dispose() }; scope.cancel() }
    }

    private class Ptp : TouchpadSink {
        var epoch = 1
        val frames = mutableListOf<Pair<Int, Int>>()
        override fun frame(contacts: List<PtpContact>, button: Boolean) = error("Capture first")
        override fun captureSession(): TouchpadSink {
            val accepted = epoch
            return object : TouchpadSink {
                override fun isCurrent() = accepted == epoch
                override fun frame(contacts: List<PtpContact>, button: Boolean) {
                    if (isCurrent()) frames += accepted to contacts.size
                }
            }
        }
    }

    @Test fun joystickDirectionUpCannotReleaseAReplacementKeyboard() {
        val scope = CoroutineScope(SupervisorJob())
        var epoch = 1
        val reports = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        val keyboard = HidKeyboardSender(scope, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray) = error("Capture first")
            override fun captureSession(): HidReportSink {
                val accepted = epoch
                return object : HidReportSink {
                    override fun isCurrent() = accepted == epoch
                    override fun send(reportId: Int, data: ByteArray): Boolean {
                        if (!isCurrent()) return false
                        reports += accepted to data.copyOf()
                        return true
                    }
                }
            }
        }, { InputMode.BIG5 }, { false })
        fun drain() = runBlocking {
            val finished = CompletableDeferred<Unit>()
            keyboard.launchInput { finished.complete(Unit) }
            withTimeout(2000) { finished.await() }
        }
        var pane: JoystickPane? = null
        lateinit var stick: JoystickView
        try {
            main {
                val container = LinearLayout(context())
                pane = JoystickPane(container.context, keyboard, Mouse())
                pane!!.install(container)
                stick = (container.getChildAt(0) as ViewGroup).getChildAt(0) as JoystickView
                stick.layout(0, 0, 200, 200)
                touch(stick, MotionEvent.ACTION_DOWN, 100f, 100f)
                touch(stick, MotionEvent.ACTION_MOVE, 180f, 100f)
            }
            drain()
            assertTrue(reports.any { it.first == 1 && it.second[2] != 0.toByte() })
            main { epoch++; touch(stick, MotionEvent.ACTION_UP, 180f, 100f) }
            drain()
            assertTrue(reports.none { it.first == 2 })
            main {
                touch(stick, MotionEvent.ACTION_DOWN, 100f, 100f)
                touch(stick, MotionEvent.ACTION_MOVE, 20f, 100f)
            }
            drain()
            assertTrue(reports.any { it.first == 2 && it.second[2] != 0.toByte() })
            main { touch(stick, MotionEvent.ACTION_UP, 20f, 100f) }
            drain()
            assertTrue(reports.last().second.all { it == 0.toByte() })
        } finally { main { pane?.dispose() }; scope.cancel() }
    }

    @Test fun ptpLateMoveAndUpDoNotCaptureAReplacement() = main {
        val sink = Ptp()
        val handler = PtpTouchHandler(sink) { true }
        val view = View(context()).apply {
            layout(0, 0, 200, 200)
            setOnTouchListener(handler)
        }
        touch(view, MotionEvent.ACTION_DOWN, 20f, 20f)
        sink.epoch++
        touch(view, MotionEvent.ACTION_MOVE, 30f, 30f)
        touch(view, MotionEvent.ACTION_UP, 30f, 30f)
        assertEquals(listOf(1 to 1), sink.frames)
        touch(view, MotionEvent.ACTION_DOWN, 40f, 40f)
        handler.reset()
        assertEquals(listOf(1 to 1, 2 to 1, 2 to 0), sink.frames)
    }

    @Test fun switchingPtpToRelativeReleasesOldContactsAndIgnoresOldFinger() {
        val scope = CoroutineScope(SupervisorJob())
        try { main {
            val binding = ActivityMainBinding.inflate(LayoutInflater.from(context()))
            val hid = Mouse(); val spp = Mouse(); val ptp = Ptp()
            var nativePtp = true
            val router = RoutingMouseSink(hid, spp) { if (nativePtp) InputRoutes.Pointer.HID_PTP else InputRoutes.Pointer.SPP_MOUSE }
            val reset = TouchPadBinder.bind(binding, router, { true }, scope, ptp, { nativePtp })
            val view = binding.touchPad
            view.layout(0, 0, 200, 200)
            touch(view, MotionEvent.ACTION_DOWN, 50f, 50f)
            nativePtp = false
            touch(view, MotionEvent.ACTION_MOVE, 100f, 100f)
            touch(view, MotionEvent.ACTION_UP, 100f, 100f)
            assertEquals(listOf(1 to 1, 1 to 0), ptp.frames)
            assertTrue(hid.moves.isEmpty()); assertTrue(spp.moves.isEmpty())
            reset()
        } } finally { scope.cancel() }
    }
}
