package io.github.daoheyan.btyport.input

import android.app.ActivityManager
import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.Handler
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.MainActivity
import io.github.daoheyan.btyport.SplashScreen
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.connection.BluetoothController
import io.github.daoheyan.btyport.connection.BtServiceBinding
import io.github.daoheyan.btyport.connection.ConnectionManager
import io.github.daoheyan.btyport.state.SppPhase
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Test-only deadline replacement; product delays and permissions remain unchanged. */
@RunWith(AndroidJUnit4::class)
class UiTimingDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)

    @Test fun compareSplashDeadlineWithWindowReadiness() {
        assumeTrue("Opt in with uiTiming=1; existing Bluetooth permissions required",
            InstrumentationRegistry.getArguments().getString("uiTiming") == "1")
        val context = instrumentation.targetContext
        val app = context.applicationContext as Application
        for (mode in listOf("1500", "focus", "1500")) {
            for (background in listOf(false, true)) repeat(3) { run ->
                val resumedAt = java.util.concurrent.atomic.AtomicLong()
                val splashRef = java.util.concurrent.atomic.AtomicReference<SplashScreen>()
                val stopped = java.util.concurrent.CountDownLatch(1)
                val sentToBackground = java.util.concurrent.atomic.AtomicBoolean()
                val mainResumes = java.util.concurrent.atomic.AtomicInteger()
                val listeners = java.util.IdentityHashMap<Activity, ViewTreeObserver.OnWindowFocusChangeListener>()
                val callbacks = object : Application.ActivityLifecycleCallbacks {
                    override fun onActivityResumed(activity: Activity) {
                        if (activity is MainActivity) mainResumes.incrementAndGet()
                        if (activity !is SplashScreen) return
                        splashRef.set(activity)
                        resumedAt.set(SystemClock.elapsedRealtime())
                        if (mode == "focus") {
                            val handler = activity.javaClass.getDeclaredField("handler").apply { isAccessible = true }.get(activity) as Handler
                            val enter = activity.javaClass.getDeclaredField("enterMainRunnable").apply { isAccessible = true }.get(activity) as Runnable
                            val pending = activity.javaClass.getDeclaredField("pendingAction").apply { isAccessible = true }.get(activity)
                            check(checkNotNull(pending).toString() == "ENTER_MAIN") { "Permission-dialog branch is not this experiment" }
                            handler.removeCallbacks(enter)
                            fun ready() = activity.hasWindowFocus() &&
                                activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                            val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                                if (focused) handler.post { if (ready()) enter.run() }
                            }
                            listeners.put(activity, listener)?.let {
                                activity.window.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(it)
                            }
                            activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(listener)
                            handler.post { if (ready()) enter.run() }
                        }
                        if (background && sentToBackground.compareAndSet(false, true)) {
                            check(activity.moveTaskToBack(true))
                        }
                    }
                    override fun onActivityStopped(activity: Activity) {
                        if (activity is SplashScreen) stopped.countDown()
                        listeners.remove(activity)?.let {
                            activity.window.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(it)
                        }
                    }
                    override fun onActivityDestroyed(activity: Activity) {
                        listeners.remove(activity)?.let {
                            activity.window.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(it)
                        }
                    }
                    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
                    override fun onActivityStarted(activity: Activity) = Unit
                    override fun onActivityPaused(activity: Activity) = Unit
                    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
                }
                val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
                val client = BtServiceBinding(context.applicationContext)
                var launched: MainActivity? = null
                main { app.registerActivityLifecycleCallbacks(callbacks) }
                instrumentation.addMonitor(monitor)
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                        "am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen"
                    )).bufferedReader().use { it.readText() }
                    if (background) {
                        assertTrue("Splash must actually stop", stopped.await(8, java.util.concurrent.TimeUnit.SECONDS))
                        SystemClock.sleep(350)
                        assertEquals("Stopped Splash must not enter Main in background", 0, mainResumes.get())
                        instrumentation.uiAutomation.adoptShellPermissionIdentity(
                            android.Manifest.permission.REORDER_TASKS, "android.permission.START_ACTIVITIES_FROM_BACKGROUND")
                        try { context.getSystemService(ActivityManager::class.java).moveTaskToFront(splashRef.get().taskId, 0) }
                        finally { instrumentation.uiAutomation.dropShellPermissionIdentity() }
                    }
                    launched = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 10_000) as? MainActivity)
                    val owner = launched
                    assertTrue("Main must obtain actual window focus", await(8_000) { owner.hasWindowFocus() })
                    assertEquals("Exactly one Main launch", 1, mainResumes.get())
                    report("SPLASH_TIMING mode=$mode background=$background run=$run mainFocusObservedMs=${SystemClock.elapsedRealtime() - resumedAt.get()}")
                } finally {
                    instrumentation.removeMonitor(monitor)
                    try {
                        main { client.bind() }
                        assertTrue("Cleanup Service binding required", await(8_000) { client.isBound() })
                        main {
                            client.commands!!.shutdownConnection()
                            launched?.finishAffinity()
                            splashRef.get()?.takeUnless { it.isDestroyed }?.finish()
                        }
                        val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                        assertTrue("Actual cleanup must finish between phases", await(8_000) {
                            prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                        })
                    } finally {
                        main {
                            client.unbind()
                            app.unregisterActivityLifecycleCallbacks(callbacks)
                            listeners.forEach { (activity, listener) ->
                                activity.window.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
                            }
                        }
                    }
                }
            }
        }
        report("SPLASH_TIMING_ORDERLY all phases complete; granted-permission branch only")
    }

    @Test fun compareKeyboardDeadlineAndCancellation() {
        assumeTrue("Opt in on the paired phone with uiTiming=1",
            InstrumentationRegistry.getArguments().getString("uiTiming") == "1")
        val context = instrumentation.targetContext
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        val client = BtServiceBinding(context.applicationContext)
        var activity: MainActivity? = null
        try {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen"
            )).bufferedReader().use { it.readText() }
            activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity)
            val owner = activity
            main { client.bind() }
            assertTrue("Requires an actual ready paired-host baseline", await(35_000) {
                owner.hasWindowFocus() && client.isBound() && ConnectionManager.currentSpp.phase == SppPhase.READY
            })
            val bridge = inputOf(owner).textInput as TextInputBridge
            val input = owner.findViewById<BTyPortInputView>(R.id.hiddenInput)
            val show = bridge.javaClass.getDeclaredField("showKeyboardRunnable").apply { isAccessible = true }
                .get(bridge) as Runnable
            val gate = bridge.javaClass.getDeclaredField("inputSessions").apply { isAccessible = true }
                .get(bridge) as InputSessionGate
            val imm = context.getSystemService(InputMethodManager::class.java)
            fun imeVisible() = owner.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
            fun dismiss() {
                main { bridge.dismissKeyboard() }
                assertTrue("Dismiss must clear focus and hide the real IME", await(8_000) {
                    !input.hasFocus() && !imeVisible()
                })
            }
            fun showWithDelay(waitMs: Long) = main {
                bridge.showKeyboard()
                if (waitMs != 200L) {
                    input.removeCallbacks(show)
                    input.postDelayed(show, waitMs)
                }
            }
            for (waitMs in listOf(200L, 0L, 200L)) {
                repeat(3) { run ->
                    dismiss()
                    val started = SystemClock.elapsedRealtime()
                    showWithDelay(waitMs)
                    assertTrue("Focus, active InputConnection and visible IME must return", await(8_000) {
                        input.hasFocus() && imm.isActive(input) && imeVisible()
                    })
                    report("KEYBOARD_TIMING waitMs=$waitMs run=$run visibleObservedMs=${SystemClock.elapsedRealtime() - started}")

                    // Exercise the actual long-press listener without committing any text.
                    val generation = gate.capture()
                    main { assertTrue(owner.findViewById<android.view.View>(R.id.btnKeyboardToggle).performLongClick()) }
                    assertFalse("Long press must invalidate old IME callbacks", gate.isCurrent(generation))
                    assertTrue("Long press must reopen the real keyboard", await(8_000) {
                        input.hasFocus() && imm.isActive(input) && imeVisible()
                    })

                    dismiss()
                    // Reproduce show/dismiss in the same main-loop turn.
                    main {
                        bridge.showKeyboard()
                        if (waitMs != 200L) { input.removeCallbacks(show); input.postDelayed(show, waitMs) }
                        bridge.dismissKeyboard()
                    }
                    SystemClock.sleep(350)
                    main { assertFalse(input.hasFocus()); assertFalse(imeVisible()) }
                    report("KEYBOARD_CANCEL waitMs=$waitMs run=$run dismissed=true staleShow=false")
                }
                dismiss()
                main { assertTrue(owner.moveTaskToBack(true)) }
                assertTrue("Main must lose foreground focus", await(8_000) { !owner.hasWindowFocus() })
                showWithDelay(waitMs)
                SystemClock.sleep(350)
                main { assertFalse("Background show must not acquire input focus", input.hasFocus()) }
                instrumentation.uiAutomation.adoptShellPermissionIdentity(
                    android.Manifest.permission.REORDER_TASKS, "android.permission.START_ACTIVITIES_FROM_BACKGROUND")
                try { context.getSystemService(ActivityManager::class.java).moveTaskToFront(owner.taskId, 0) }
                finally { instrumentation.uiAutomation.dropShellPermissionIdentity() }
                assertTrue("Same Activity must resume", await(8_000) { owner.hasWindowFocus() })
                dismiss()
                report("KEYBOARD_BACKGROUND waitMs=$waitMs noBackgroundFocus=true resumed=true")
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            try {
                if (activity != null) {
                    main { client.bind() }
                    assertTrue("Cleanup Service binding required", await(8_000) { client.isBound() })
                    main { client.commands!!.shutdownConnection(); activity.finishAffinity() }
                    val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                    assertTrue("Actual cleanup must finish before runner exit", await(8_000) {
                        prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                    })
                    report("UI_TIMING_ORDERLY")
                }
            } finally { main { client.unbind() } }
        }
    }

    private fun await(timeout: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeout
        do {
            var ok = false
            main { ok = condition() }
            if (ok) return true
            SystemClock.sleep(10)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun report(message: String) = instrumentation.sendStatus(2, Bundle().apply {
        putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$message\n")
    })
}
