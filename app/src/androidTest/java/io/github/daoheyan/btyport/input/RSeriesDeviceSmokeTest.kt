package io.github.daoheyan.btyport.input

import android.app.Instrumentation
import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.CompoundButton
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.daoheyan.btyport.MainActivity
import io.github.daoheyan.btyport.CrashMarker
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.connection.ConnectionManager
import io.github.daoheyan.btyport.connection.SppNeed
import io.github.daoheyan.btyport.connection.BluetoothController
import io.github.daoheyan.btyport.connection.BtServiceBinding
import io.github.daoheyan.btyport.hid.HidKeyboardSender
import io.github.daoheyan.btyport.hid.HidScope
import io.github.daoheyan.btyport.spp.SppController
import io.github.daoheyan.btyport.spp.TouchPacket
import io.github.daoheyan.btyport.state.ConnectionState
import io.github.daoheyan.btyport.state.ConnectionNotice
import io.github.daoheyan.btyport.state.SppPhase
import io.github.daoheyan.btyport.state.SppStatusEvent
import io.github.daoheyan.btyport.state.SppStatusReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in live input, requiring existing HID pairing and a scratch editor focused.
 * rseriesLive=1 enables the Windows rejection probe; rseriesFcitx=1 enables Linux text.
 * Windows observation must show only "sppprobe789\nrecover123\n", without AFTER markers.
 * Linux receipts need separate verification of the saved host UTF-8 content.
 * rseriesMouse=1 enables bounded Windows touchpad gestures on a safe host canvas.
 */
@RunWith(AndroidJUnit4::class)
class RSeriesDeviceSmokeTest {
    /** Requires a focused, empty Windows scratch target; actual content/UP is checked on host. */
    @Test
    fun windowsTextEnterBackspaceAndResetDiscardQueuedInput() {
        assumeTrue("Live ordered input is disabled; opt in with rseriesOrder=1",
            InstrumentationRegistry.getArguments().getString("rseriesOrder") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        var launchedActivity: MainActivity? = null
        var keyboard: HidKeyboardSender? = null
        try {
            val command = "am start -W -n ${instrumentation.targetContext.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { Log.i(TAG, "ORDER_LAUNCH ${it.readText().trim()}") }
            val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity)
            launchedActivity = activity
            assertTrue("Windows HID/SPP must be ready", waitForUi(activity, 35_000) {
                ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY &&
                    it.findViewById<CompoundButton>(R.id.sppToggleSwitch).isChecked
            })
            assertTrue("Requires Windows Helper", SppController.capabilities?.touchInject == true)
            val sender = inputOf(activity).keyboard as HidKeyboardSender
            keyboard = sender
            fun drain() {
                val done = sender.launchInput { HidScope.KeyboardMutex.withLock { } }
                runBlocking { withTimeout(35_000) { done.join() } }
                assertTrue("Input drain must not be cancelled", !done.isCancelled)
            }
            val connection = openConnection(activity)
            onActivity(activity) {
                assertTrue(connection.commitText("order測試🙂\nX", 1))
                assertTrue(connection.deleteSurroundingText(1, 0))
                assertTrue(connection.commitText("done", 1))
            }
            drain()
            assertTrue("Ordered input must preserve the input session", inputView(activity).hasFocus())
            Log.i(TAG, "ORDER_DRAINED expected host prefix=order測試🙂\\ndone")

            onActivity(activity) { sender.pressKey(0x04) } // Hold A until the actual reset/all-up.
            drain()
            SystemClock.sleep(80) // Bounded host observation, shorter than normal key-repeat startup.
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val blocked = sender.launchInput {
                HidScope.KeyboardMutex.withLock { entered.complete(Unit); gate.await() }
            }
            try {
                runBlocking { withTimeout(8_000) { entered.await() } }
                onActivity(activity) {
                    assertTrue(connection.commitText("STALE\n", 1))
                    sender.resetImmediately()
                }
            } finally {
                blocked.cancel()
                runBlocking { withTimeout(8_000) { blocked.join() } }
            }
            val fresh = openConnection(activity)
            onActivity(activity) { assertTrue(fresh.commitText("fresh", 1)) }
            drain()
            assertTrue("Fresh input must remain ready", inputView(activity).hasFocus())
            assertEquals(SppPhase.READY, ConnectionManager.currentSpp.phase)
            Log.i(TAG, "ORDER_RESET_LOCAL_ASSERTIONS_PASSED expected host=order測試🙂\\ndoneafresh; " +
                "no STALE; Enter/Backspace/A DOWN-UP and saved UTF-8 require host evidence")
        } finally {
            instrumentation.removeMonitor(monitor)
            try { launchedActivity?.let { onActivity(it) { keyboard?.resetImmediately() } } }
            finally { launchedActivity?.let { shutdownBeforeRunnerExit(it) } }
        }
    }

    /** Host pointer input is opt-in; connection assertions are not delivery receipts. */
    @Test
    fun windowsTouchpadMovesDragsCancelsAndScrolls() {
        assumeTrue("Live mouse input is disabled; opt in with rseriesMouse=1",
            InstrumentationRegistry.getArguments().getString("rseriesMouse") == "1")
        val phase = InstrumentationRegistry.getArguments().getString("rseriesMousePhase") ?: "all"
        require(phase == "all" || phase == "scroll") { "rseriesMousePhase must be all or scroll" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        var launchedActivity: MainActivity? = null
        var pad: View? = null
        var downTime = 0L
        var touching = false
        try {
            val command = "am start -W -n ${instrumentation.targetContext.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { Log.i(TAG, "MOUSE_LAUNCH ${it.readText().trim()}") }
            val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity)
            launchedActivity = activity
            assertTrue("Windows HID/SPP and the visible touchpad must become ready", waitForUi(activity, 35_000) {
                val view = it.findViewById<View>(R.id.touchPad)
                ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY &&
                    SppController.capabilities?.touchInject == true &&
                    it.hasWindowFocus() && view.isShown && view.width >= 200 && view.height >= 200
            })
            val host = (ConnectionManager.state.value as ConnectionState.Connected).address
            onActivity(activity) { pad = it.findViewById(R.id.touchPad) }
            val view = checkNotNull(pad)
            val x = view.width * 0.5f
            val y = view.height * 0.5f
            fun event(action: Int, px: Float, py: Float, second: Boolean = false) {
                if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
                val count = if (second) 2 else 1
                val properties = Array(count) { id -> MotionEvent.PointerProperties().apply {
                    this.id = id; toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                val coordinates = Array(count) { id -> MotionEvent.PointerCoords().apply {
                    this.x = px + id * 60f; this.y = py; pressure = 1f; size = 1f
                } }
                val motion = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    count, properties, coordinates, 0, 0, 1f, 1f, 0, 0,
                    android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                try {
                    onActivity(activity) {
                        assertEquals("Pointer probe must keep its host", host,
                            (ConnectionManager.state.value as? ConnectionState.Connected)?.address)
                        assertEquals(SppPhase.READY, ConnectionManager.currentSpp.phase)
                        assertTrue("Real touchpad must consume the gesture", view.dispatchTouchEvent(motion))
                    }
                    touching = action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL
                } finally { motion.recycle() }
                SystemClock.sleep(40)
            }
            if (phase == "all") {
                Log.i(TAG, "MOUSE_PHASE move small rectangle")
                event(MotionEvent.ACTION_DOWN, x, y)
                event(MotionEvent.ACTION_MOVE, x + 24, y)
                event(MotionEvent.ACTION_MOVE, x + 24, y + 24)
                event(MotionEvent.ACTION_MOVE, x, y + 24)
                event(MotionEvent.ACTION_MOVE, x, y)
                event(MotionEvent.ACTION_UP, x, y)
                SystemClock.sleep(500)
                fun drag(end: Int) {
                    // The second tap moves before the hold timer, exercising the actual drag gesture.
                    event(MotionEvent.ACTION_DOWN, x, y)
                    event(MotionEvent.ACTION_UP, x, y)
                    event(MotionEvent.ACTION_DOWN, x, y)
                    event(MotionEvent.ACTION_MOVE, x + 24, y)
                    event(MotionEvent.ACTION_MOVE, x + 48, y + 16)
                    event(end, x + 48, y + 16)
                    SystemClock.sleep(500)
                }
                Log.i(TAG, "MOUSE_PHASE double tap drag then UP")
                drag(MotionEvent.ACTION_UP)
                Log.i(TAG, "MOUSE_PHASE double tap drag then CANCEL")
                drag(MotionEvent.ACTION_CANCEL)
            }
            Log.i(TAG, "MOUSE_PHASE two finger vertical and horizontal scroll")
            event(MotionEvent.ACTION_DOWN, x - 30, y)
            event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), x - 30, y, true)
            event(MotionEvent.ACTION_MOVE, x - 30, y + 16, true) // Lock to scroll, not pinch.
            event(MotionEvent.ACTION_MOVE, x - 30, y + 40, true)
            event(MotionEvent.ACTION_MOVE, x - 30, y + 16, true)
            event(MotionEvent.ACTION_MOVE, x - 6, y + 16, true)
            event(MotionEvent.ACTION_MOVE, x - 30, y + 16, true)
            event(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), x - 30, y + 16, true)
            event(MotionEvent.ACTION_UP, x - 30, y + 16)
            SystemClock.sleep(1_000) // Observation window; mouse packets have no delivery ACK.
            onActivity(activity) {
                assertEquals(host, (ConnectionManager.state.value as? ConnectionState.Connected)?.address)
                assertEquals(SppPhase.READY, ConnectionManager.currentSpp.phase)
            }
            Log.i(TAG, "MOUSE_LOCAL_ASSERTIONS_PASSED real touchpad; host movement, release and scroll require observation")
        } finally {
            instrumentation.removeMonitor(monitor)
            launchedActivity?.let { activity ->
                try {
                    if (touching) {
                        val cancel = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                        try { onActivity(activity) { pad?.dispatchTouchEvent(cancel) } }
                        finally { cancel.recycle() }
                    }
                } finally { shutdownBeforeRunnerExit(activity) }
            }
        }
    }

    /** Linux-only opt-in. No input unless rseriesFcitx=1, with a scratch editor focused. */
    @Test
    fun linuxSppProbeReturnsReceiptWithoutWindowsTabRejection() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Linux host input is disabled; opt in with rseriesFcitx=1",
            arguments.getString("rseriesFcitx") == "1")
        val kind = arguments.getString("rseriesFcitxText") ?: "basic"
        val text = when (kind) {
            "basic" -> "fcitx5 測試🙂\tTAB\nline2 中文\n"
            "96k", "256k" -> {
                val prefix = "FCITX5_${kind.uppercase()}_BEGIN\n"
                val suffix = "\nFCITX5_${kind.uppercase()}_END 中🙂文\n"
                val bytes = if (kind == "96k") 96 * 1024 else 256 * 1024
                prefix + "x".repeat(bytes - prefix.toByteArray(Charsets.UTF_8).size -
                    suffix.toByteArray(Charsets.UTF_8).size) + suffix
            }
            else -> error("rseriesFcitxText must be basic, 96k or 256k")
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        var launchedActivity: MainActivity? = null
        val client = BtServiceBinding(instrumentation.targetContext.applicationContext)
        try {
            val command = "am start -W -n ${instrumentation.targetContext.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { Log.i(TAG, "LINUX_LAUNCH ${it.readText().trim()}") }
            val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity)
            launchedActivity = activity
            assertTrue("Existing Linux HID/SPP pairing must become ready", waitForUi(activity, 35_000) {
                ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY
            })
            val capabilities = checkNotNull(SppController.capabilities)
            assertTrue("This probe requires a Linux text peer with staged support",
                capabilities.meetsBaseline && !capabilities.touchInject)
            onActivity(activity) { client.bind() }
            assertTrue("Probe must bind the running Service", waitForUi(activity, 8_000) { client.isBound() })
            val destination = checkNotNull(checkNotNull(client.commands).captureHidDestination())
            Log.i(TAG, "LINUX_PROBE kind=$kind bytes=${bytes.size} sha256=$hash")
            // Send through the real binding/command endpoint/session/outbox. Keep TAB and newline in
            // the SPP payload; this tests commitString, independently of HID Enter routing.
            assertEquals("Linux peer did not acknowledge the complete probe",
                io.github.daoheyan.btyport.spp.SppDeliveryResult.DELIVERED, runBlocking {
                    checkNotNull(client.commands).sppSendText(text, destination)
                })
            assertEquals("Probe must stay on the same HID destination", destination, checkNotNull(client.commands).captureHidDestination())
            assertEquals(SppPhase.READY, ConnectionManager.currentSpp.phase)
            Log.i(TAG, "LINUX_RECEIPT_PASSED kind=$kind; saved host UTF-8 bytes require separate verification")
        } finally {
            instrumentation.removeMonitor(monitor)
            try { launchedActivity?.let { shutdownBeforeRunnerExit(it) } }
            finally { instrumentation.runOnMainSync { client.unbind() } }
        }
    }

    /** Switch-only probe: no text, keys, pointer input, or host IME changes. */
    @Test
    fun sppSwitchTracksReadinessAndKeepsManualOffAcrossRecreation() {
        assumeTrue("Live switch test is disabled; opt in with rseriesSwitch=1",
            InstrumentationRegistry.getArguments().getString("rseriesSwitch") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        val notices = CopyOnWriteArrayList<SppStatusEvent>()
        val client = BtServiceBinding(instrumentation.targetContext.applicationContext)
        val noticeScope = CoroutineScope(Dispatchers.Unconfined)
        noticeScope.launch(start = CoroutineStart.UNDISPATCHED) {
            ConnectionManager.notices.collect { notice ->
                if (notice is ConnectionNotice.SppStatus) notices.add(notice.event)
            }
        }
        var launchedActivity: MainActivity? = null
        try {
            val command = "am start -W -n ${instrumentation.targetContext.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { Log.i(TAG, "SWITCH_LAUNCH ${it.readText().trim()}") }
            var activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity)
            launchedActivity = activity
            assertTrue("Paired HID and SPP handshake must become ready", waitForUi(activity, 35_000) {
                ConnectionManager.currentSpp.phase == SppPhase.READY &&
                    ConnectionManager.sppState.value.phase == SppPhase.READY &&
                    it.findViewById<CompoundButton>(R.id.sppToggleSwitch).isChecked &&
                    notices.any { notice -> notice.connected &&
                        notice.session.address == (ConnectionManager.state.value as? ConnectionState.Connected)?.address }
            })
            val host = (ConnectionManager.state.value as ConnectionState.Connected).address
            val initialSession = notices.last { it.connected && it.session.address == host }.session
            onActivity(activity) { client.bind() }
            assertTrue("Pointer owner probe must bind the real Service", waitForUi(activity, 8_000) { client.isBound() })
            val pointerOwner = checkNotNull(checkNotNull(client.commands).captureDestination(SppNeed.TOUCH)?.second)
            assertEquals(initialSession, pointerOwner)
            // Valid empty TOUCH: tests acceptance without mouse, buttons, contacts, or IME input.
            val emptyTouch = TouchPacket().toByteArray()
            saveSwitchScreenshot("w10-ready.png")
            onActivity(activity) { it.findViewById<CompoundButton>(R.id.sppToggleSwitch).performClick() }
            assertTrue("Manual off must immediately stop SPP while HID survives", waitForUi(activity, 8_000) {
                (ConnectionManager.state.value as? ConnectionState.Connected)?.let { state ->
                    state.address == host && ConnectionManager.currentSpp.phase != SppPhase.READY
                } == true && ConnectionManager.sppState.value.phase == SppPhase.IDLE &&
                    !it.findViewById<CompoundButton>(R.id.sppToggleSwitch).isChecked
            })
            saveSwitchScreenshot("w10-off.png")
            assertTrue("Disconnect notice must retain the departing session owner", notices.any {
                it.session == initialSession && it.reason == SppStatusReason.DISCONNECT_REQUESTED
            })
            assertTrue("Manual off must reject captured TOUCH", !checkNotNull(client.commands).sppSendTouch(pointerOwner, emptyTouch))
            val oldActivity = activity
            onActivity(activity) { it.recreate() }
            activity = waitForRecreatedActivity(oldActivity)
            launchedActivity = activity
            assertTrue("Recreated Activity must bind the surviving HID session", waitForUi(activity, 8_000) {
                it.hasWindowFocus() && (ConnectionManager.state.value as? ConnectionState.Connected)?.address == host
            })
            // Observe the settled recreation; no automatic connect may override off.
            val deadline = SystemClock.elapsedRealtime() + 6_000
            while (SystemClock.elapsedRealtime() < deadline) {
                onActivity(activity) {
                    assertEquals(SppPhase.IDLE, ConnectionManager.sppState.value.phase)
                    assertTrue("Recreation must preserve manual off", !it.findViewById<CompoundButton>(R.id.sppToggleSwitch).isChecked)
                }
                SystemClock.sleep(50)
            }
            onActivity(activity) { it.findViewById<CompoundButton>(R.id.sppToggleSwitch).performClick() }
            assertTrue("Manual reconnect must show ON only after readiness", waitForUi(activity, 35_000) {
                val checked = it.findViewById<CompoundButton>(R.id.sppToggleSwitch).isChecked
                if (checked) {
                    assertEquals(SppPhase.READY, ConnectionManager.sppState.value.phase)
                    assertTrue(ConnectionManager.currentSpp.phase == SppPhase.READY)
                }
                checked
            })
            saveSwitchScreenshot("w10-reconnected.png")
            val reconnectedSession = notices.last { it.connected && it.session.address == host }.session
            assertTrue("Reconnect must announce a new session for the same host",
                reconnectedSession.generation > initialSession.generation)
            assertEquals(reconnectedSession, checkNotNull(client.commands).captureDestination(SppNeed.TOUCH)?.second)
            assertTrue("Old same-address pointer owner must not adopt the reconnected session",
                !checkNotNull(client.commands).sppSendTouch(pointerOwner, emptyTouch))
            assertTrue("Fresh pointer owner must accept a no-input frame",
                checkNotNull(client.commands).sppSendTouch(reconnectedSession, emptyTouch))
            Log.i(TAG, "POINTER_OWNER_ASSERTIONS_PASSED manual off, stale same-address owner rejected, fresh empty TOUCH accepted")
            Log.i(TAG, "SWITCH_ASSERTIONS_PASSED ready, manual off, recreation, manual reconnect")
            Log.i(TAG, "TYPED_NOTICE_ASSERTIONS_PASSED current host, departing owner, fresh generation")
        } finally {
            instrumentation.removeMonitor(monitor)
            try { launchedActivity?.let { shutdownBeforeRunnerExit(it) } }
            finally {
                noticeScope.cancel()
                instrumentation.runOnMainSync { client.unbind() }
            }
        }
    }

    private fun saveSwitchScreenshot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        SystemClock.sleep(300) // Let the drawn frame and switch animation match the asserted state.
        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        java.io.File(instrumentation.targetContext.cacheDir, name).outputStream().use {
            assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        screenshot.recycle()
    }

    private fun waitForRecreatedActivity(oldActivity: MainActivity): MainActivity {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var resumed: MainActivity? = null
            instrumentation.runOnMainSync {
                resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull { it !== oldActivity }
            }
            resumed?.let { return it }
            SystemClock.sleep(50)
        }
        error("Recreation must resume a new MainActivity instance")
    }

    @Test
    fun wholeStringSppCommitRejectsInvalidTextAndReopensFreshSession() {
        assumeTrue(
            "Live host input is disabled; opt in with rseriesLive=1",
            InstrumentationRegistry.getArguments().getString("rseriesLive") == "1",
        )
        InstrumentationRegistry.getArguments().getString("rseriesExpectedDirty")?.let { expected ->
            assertTrue("rseriesExpectedDirty must be 0 or 1", expected == "0" || expected == "1")
            assertEquals("Cold-start dirty marker differs from the expected prior exit", expected == "1", CrashMarker.wasDirtyRestart)
            Log.i(TAG, "COLD_START_MARKER dirty=${CrashMarker.wasDirtyRestart}")
        }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        var launchedActivity: MainActivity? = null
        try {
            // Shell-start the exported entry point so MIUI permits the normal foreground launch.
            val command = "am start -W -n ${instrumentation.targetContext.packageName}/io.github.daoheyan.btyport.SplashScreen"
            val launchOutput = ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(command),
            ).bufferedReader().use { it.readText() }
            Log.i(TAG, "SPLASH_LAUNCH ${launchOutput.trim()}")
            val activity = instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity
            assertNotNull("Splash must launch the real MainActivity", activity)
            val mainActivity = checkNotNull(activity)
            launchedActivity = mainActivity

            assertTrue("An existing HID/SPP connection must be ready", waitForUi(mainActivity, 35_000) {
                val state = ConnectionManager.state.value as? ConnectionState.Connected
                ConnectionManager.currentSpp.phase == SppPhase.READY && it.findViewById<CompoundButton>(R.id.sppToggleSwitch).isChecked
            })
            val host = (ConnectionManager.state.value as ConnectionState.Connected).address
            assertTrue("This rejection probe requires a Windows Helper peer", SppController.capabilities?.touchInject == true)

            val connection = openConnection(mainActivity)
            Log.i(TAG, "BASELINE_COMMIT sppprobe789\\n through real TextInputBridge")
            onActivity(mainActivity) { assertTrue(connection.commitText("sppprobe789\n", 1)) }
            // A failed baseline is distinguishable from the intentional rejection below.
            SystemClock.sleep(1_000)
            onActivity(mainActivity) {
                assertTrue("Baseline unexpectedly closed the input session", inputView(it).hasFocus())
            }

            Log.i(TAG, "REJECTION_COMMIT literal TAB, then newline AFTER; enqueue AFTER_QUEUE")
            onActivity(mainActivity) {
                assertTrue(connection.commitText("FAIL\tVALUE\nAFTER", 1))
                // This separate command is accepted into the same generation before failure
                // is reported; the failure gate must discard it as well as the paste suffix.
                assertTrue(connection.commitText("AFTER_QUEUE\n", 1))
            }
            assertTrue("Rejected SPP text must dismiss focus and the soft keyboard", waitForUi(mainActivity, 35_000) {
                val insets = ViewCompat.getRootWindowInsets(it.window.decorView)
                !inputView(it).hasFocus() && insets != null && !insets.isVisible(WindowInsetsCompat.Type.ime())
            })
            Log.i(TAG, "REJECTION_OBSERVED input focus cleared and IME hidden; host must have neither AFTER marker")

            // The malformed TEXT intentionally closes the peer session. Do not recover
            // via per-character HID while the host's Chinese IME may still be enabled.
            assertTrue("The same host must reconnect SPP before the recovery probe", waitForUi(mainActivity, 35_000) {
                val state = ConnectionManager.state.value as? ConnectionState.Connected
                state != null && state.address == host && ConnectionManager.currentSpp.phase == SppPhase.READY &&
                    it.findViewById<CompoundButton>(R.id.sppToggleSwitch).isChecked
            })
            assertEquals(host, (ConnectionManager.state.value as ConnectionState.Connected).address)
            val freshConnection = openConnection(mainActivity)
            Log.i(TAG, "RECOVERY_COMMIT recover123\\n after explicit keyboard reopen with SPP ready")
            onActivity(mainActivity) { assertTrue(freshConnection.commitText("recover123\n", 1)) }
            SystemClock.sleep(1_000)
            onActivity(mainActivity) { assertTrue("Recovery unexpectedly closed input", inputView(it).hasFocus()) }
            Log.i(TAG, "LOCAL_ASSERTIONS_PASSED host receipt/absence requires separate observation")
        } finally {
            instrumentation.removeMonitor(monitor)
            launchedActivity?.let { activity ->
                shutdownBeforeRunnerExit(activity)
            }
        }
    }

    private fun shutdownBeforeRunnerExit(activity: MainActivity) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val client = BtServiceBinding(context.applicationContext)
        onActivity(activity) { client.bind() }
        try {
            // A failed recreation assertion can leave this reference destroyed. Binding and
            // Service cleanup still have to run before the instrumentation process exits.
            val bindingDeadline = SystemClock.elapsedRealtime() + 8_000
            var bound = false
            do {
                onActivity(activity) { bound = client.isBound() }
                if (!bound) SystemClock.sleep(50)
            } while (!bound && SystemClock.elapsedRealtime() < bindingDeadline)
            assertTrue("Cleanup must bind the existing Service", bound)
            onActivity(activity) {
                checkNotNull(client.commands).shutdownConnection()
                if (!it.isDestroyed) it.finishAffinity()
            }
            // The instrumentation runner terminates its process. Wait for actual Service
            // cleanup instead of turning an otherwise successful test into an abrupt exit.
            val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
            val deadline = SystemClock.elapsedRealtime() + 8_000
            while (prefs.getString("app_shutdown_v2", null) != "ORDERLY" &&
                SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(50)
            }
            assertEquals("Service must complete orderly cleanup before runner exit", "ORDERLY",
                prefs.getString("app_shutdown_v2", null))
            Log.i(TAG, "ORDERLY_CLEANUP_COMPLETED")
        } finally {
            onActivity(activity) { client.unbind() }
        }
    }

    private fun openConnection(activity: MainActivity): InputConnection {
        assertTrue("MainActivity must have window focus before opening the keyboard", waitForUi(activity, 8_000) {
            it.hasWindowFocus()
        })
        onActivity(activity) { it.findViewById<View>(R.id.btnKeyboardToggle).performClick() }
        assertTrue("Keyboard button must focus the real input anchor", waitForUi(activity, 8_000) {
            inputView(it).hasFocus()
        })
        var connection: InputConnection? = null
        onActivity(activity) { connection = inputView(it).onCreateInputConnection(EditorInfo()) }
        assertNotNull("MainActivity must have installed the real TextInputBridge sink", connection)
        return checkNotNull(connection)
    }

    private fun inputView(activity: MainActivity): BTyPortInputView = activity.findViewById(R.id.hiddenInput)

    private fun onActivity(activity: MainActivity, action: (MainActivity) -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { action(activity) }
    }

    private fun waitForUi(
        activity: MainActivity,
        timeoutMs: Long,
        condition: (MainActivity) -> Boolean,
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            var ready = false
            onActivity(activity) { ready = !it.isDestroyed && condition(it) }
            if (ready) return true
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private companion object {
        const val TAG = "RSeriesDeviceTest"
    }
}
