package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.input.inputOf

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.MainActivity
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.connection.BluetoothController
import io.github.daoheyan.btyport.connection.BtServiceBinding
import io.github.daoheyan.btyport.connection.ConnectionManager
import io.github.daoheyan.btyport.spp.SppController
import io.github.daoheyan.btyport.state.ConnectionState
import io.github.daoheyan.btyport.state.SppPhase
import io.github.daoheyan.btyport.ui.SettingsActivity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Opt-in native input. Host must arm the dedicated blank target after READY, then write the token. */
@RunWith(AndroidJUnit4::class)
class SenderWindowsDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun waitFor(timeout: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeout
        do { if (condition()) return true; SystemClock.sleep(30) } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }
    private fun phase(value: String) {
        if (value != "READY" && value != "ORDERLY") checkHostGate()
        instrumentation.sendStatus(2, Bundle().apply { putString("btyportPhase", value) })
    }
    private fun checkHostGate() {
        val gate = File(instrumentation.targetContext.filesDir, "sender-host-gate")
        val token = InstrumentationRegistry.getArguments().getString("senderHostToken")
        assertTrue("Host foreground heartbeat expired; stop native input",
            gate.exists() && gate.readText().trim() == token && System.currentTimeMillis() - gate.lastModified() < 1000)
    }
    private fun live(action: (MainActivity, BtServiceBinding) -> Unit) {
        val token = InstrumentationRegistry.getArguments().getString("senderHostToken")
        assumeTrue("Host gate required", token != null && token.matches(Regex("[a-f0-9]{32}")))
        val context = instrumentation.targetContext
        val gate = File(context.filesDir, "sender-host-gate")
        gate.delete()
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        var activity: MainActivity? = null
        val binding = BtServiceBinding(context.applicationContext)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen"
            )).bufferedReader().use { it.readText() }
            activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity)
            main { binding.bind() }
            assertTrue("Windows HID/SPP must be ready", waitFor(35_000) {
                ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY && binding.isBound()
            })
            assertTrue(SppController.capabilities?.touchInject == true)
            phase("READY")
            assertTrue("Host did not arm the blank target", waitFor(20_000) {
                gate.exists() && gate.readText().trim() == token
            })
            action(activity, binding)
        } finally {
            gate.delete()
            instrumentation.removeMonitor(monitor)
            main {
                binding.commands?.shutdownConnection()
                activity?.finishAffinity()
            }
            val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
            assertTrue("Orderly cleanup required before runner exit", waitFor(8000) {
                prefs.getString("app_shutdown_v2", null) == "ORDERLY"
            })
            main { binding.unbind() }
            phase("ORDERLY")
        }
    }
    @Test fun realTouchpadPendingClickAndPauseReleaseOnWindows() = live { activity, _ ->
        lateinit var pad: View
        main { pad = activity.findViewById(R.id.touchPad) }
        assertTrue(waitFor(8000) { var ready = false; main { ready = pad.isShown && pad.width > 200 }; ready })
        val x = pad.width * 0.5f; val y = pad.height * 0.5f
        var downTime = 0L
        fun event(action: Int) {
            checkHostGate()
            main {
                val routing = inputOf(activity).routingMouse as RoutingMouseSink
                assertTrue("Touchpad routing owner must be valid", routing.captureSession().isCurrent())
                assertFalse("Windows touchpad must use mouse route", activity.javaClass.getDeclaredMethod("touchpadUsesPtp")
                    .apply { isAccessible = true }.invoke(activity) as Boolean)
            }
            if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
            val e = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            try { main { assertTrue(pad.dispatchTouchEvent(e)) } } finally { e.recycle() }
        }
        phase("CANCEL_PENDING")
        event(MotionEvent.ACTION_DOWN); event(MotionEvent.ACTION_UP)
        main { activity.javaClass.getDeclaredMethod("sendAllKeysUp").apply { isAccessible = true }.invoke(activity) }
        SystemClock.sleep(350)
        phase("FRESH_CLICK")
        event(MotionEvent.ACTION_DOWN); event(MotionEvent.ACTION_UP)
        SystemClock.sleep(500)
        phase("DRAG_THEN_PAUSE")
        event(MotionEvent.ACTION_DOWN); event(MotionEvent.ACTION_UP)
        SystemClock.sleep(30)
        event(MotionEvent.ACTION_DOWN)
        SystemClock.sleep(300)
        val settingsMonitor = Instrumentation.ActivityMonitor(SettingsActivity::class.java.name, null, false)
        instrumentation.addMonitor(settingsMonitor)
        try {
            main { activity.startActivity(Intent(activity, SettingsActivity::class.java)) }
            val settings = checkNotNull(instrumentation.waitForMonitorWithTimeout(settingsMonitor, 5000))
            SystemClock.sleep(350)
            main { settings.finish() }
        } finally { instrumentation.removeMonitor(settingsMonitor) }
        assertTrue(waitFor(5000) { var ready = false; main { ready = activity.hasWindowFocus() }; ready })
        phase("FRESH_AFTER_RESUME")
        event(MotionEvent.ACTION_DOWN); event(MotionEvent.ACTION_UP)
        SystemClock.sleep(500)
        phase("INPUT_COMPLETE_EXPECT_3_DOWN_3_UP")
    }
    @Test fun nativeConsumerOldReleaseDoesNotSendAllUp() = live { _, binding ->
        val reports = CopyOnWriteArrayList<Pair<ByteArray, Boolean>>()
        val delegate = ConnectionHidReportSink(binding)
        val sink = object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray) = delegate.send(reportId, data)
            override fun captureSession(): HidReportSink {
                val owner = delegate.captureSession()
                return object : HidReportSink {
                    override fun isCurrent() = owner.isCurrent()
                    override fun send(reportId: Int, data: ByteArray): Boolean {
                        val accepted = owner.send(reportId, data)
                        reports += data.copyOf() to accepted
                        return accepted
                    }
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob())
        val sender = HidConsumerSender(scope, sink)
        fun drain() = runBlocking { withTimeout(5000) { scope.coroutineContext[Job]!!.children.toList().joinAll() } }
        try {
            phase("CONSUMER_UP_DOWN_OLD_UP")
            sender.press(0xE9); drain(); SystemClock.sleep(60)
            sender.press(0xEA); sender.release(0xE9); drain(); SystemClock.sleep(60)
            assertEquals(listOf(0xE9, 0xEA), reports.map { it.first[0].toInt() and 255 })
            phase("CONSUMER_CURRENT_UP")
            sender.release(0xEA); drain()
            assertEquals(listOf(0xE9, 0xEA, 0, 0, 0), reports.map { it.first[0].toInt() and 255 })
            assertTrue("Every native HID report must be accepted", reports.all { it.second })
            phase("CONSUMER_NATIVE_ACCEPTED")
        } finally { sender.resetImmediately(); scope.cancel() }
    }
    @Test fun keyboardOverloadClosesRealImeBridgeSession() = live { activity, _ ->
        val bridge = inputOf(activity).textInput
        val gate = bridge.javaClass.getDeclaredField("inputSessions").apply { isAccessible = true }.get(bridge)
            as io.github.daoheyan.btyport.input.InputSessionGate
        val owner = gate.capture()
        lateinit var sink: io.github.daoheyan.btyport.input.BTyPortInputConnection.Sink
        main { sink = bridge.javaClass.getDeclaredMethod("createSink").apply { isAccessible = true }.invoke(bridge)
            as io.github.daoheyan.btyport.input.BTyPortInputConnection.Sink }
        phase("IME_OVERLOAD_NO_HOST_TEXT")
        runBlocking { HidScope.KeyboardMutex.lock() }
        try {
            main { repeat(HidInputSession.MAX_PENDING_COMMANDS + 1) { sink.sendText("A") } }
            assertFalse("Real bridge must close the rejected generation", gate.isCurrent(owner))
        } finally { HidScope.KeyboardMutex.unlock() }
        fun drain() = runBlocking { withTimeout(5000) { HidScope.scope.coroutineContext[Job]!!.children.toList().joinAll() } }
        drain()
        main { sink.sendText("B"); sink.sendEnter(); sink.sendBackspaces(1) }
        drain()
        assertFalse(gate.isCurrent(owner))
        main { activity.findViewById<View>(R.id.btnKeyboardToggle).performClick() }
        assertTrue("Explicit reopen restores admission", gate.isCurrent(gate.capture()))
        assertFalse("Old connection remains invalid", gate.isCurrent(owner))
        phase("IME_ABORT_AND_REOPEN_PASSED_EXPECT_NO_HOST_KEYS")
    }
}
