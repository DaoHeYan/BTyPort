package io.github.daoheyan.btyport.connection

import android.app.Instrumentation
import android.app.ActivityManager
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.widget.ListView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.MainActivity
import io.github.daoheyan.btyport.BluetoothRuntime
import io.github.daoheyan.btyport.device.DeviceHistoryRepository
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.SelectDeviceActivity
import io.github.daoheyan.btyport.state.ConnectionState
import io.github.daoheyan.btyport.state.SppPhase
import io.github.daoheyan.btyport.spp.SppController
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Opt-in real-device checks; only the registration experiment changes a timer in memory. */
@RunWith(AndroidJUnit4::class)
class HidRegistrationTimingDeviceTest {
    /** One host only: verifies the production switch path without pretending to be A -> B. */
    @Test
    fun reconnectSameHostConfirmsReuseOrBoundedRescue() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Paired host; no input; opt in with hidSwitchProbe=1", args.getString("hidSwitchProbe") == "1")
        assumeBluetoothOn()
        val runs = (args.getString("hidSwitchProbeRuns") ?: "3").toInt()
        require(runs in 1..10)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        val binding = BtServiceBinding(context.applicationContext)
        val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
        instrumentation.addMonitor(monitor)
        var activity: MainActivity? = null
        fun registration() = BluetoothController.javaClass.getDeclaredField("currentHidRelease")
            .apply { isAccessible = true }.get(BluetoothController) as BluetoothController.HidReleaseTarget
        try {
            val command = "am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { report("HID_SWITCH_PROBE_LAUNCH ${it.readText().trim()}") }
            activity = instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity
            val main = checkNotNull(activity)
            instrumentation.runOnMainSync { binding.bind() }
            assertTrue("Baseline HID/SPP must be ready; no radio reset or implicit rescue", await(35_000) {
                binding.isBound() && ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY
            })
            val commands = checkNotNull(binding.commands)
            val ptp = checkNotNull(BluetoothController.binder.registeredPtpMode)
            val address = checkNotNull(commands.captureHidDestination()).address
            var reused = 0
            var rescued = 0
            repeat(runs) { run ->
                val previousProxy = checkNotNull(BluetoothController.hidProxy)
                val previousRegistration = registration()
                val previousInput = checkNotNull(commands.captureHidDestination())
                val previousSpp = checkNotNull(SppController.captureTextDestination(address))
                val accepted = CompletableFuture<Boolean>()
                val started = SystemClock.elapsedRealtime()
                instrumentation.runOnMainSync {
                    main.lifecycleScope.launch {
                        try { accepted.complete(commands.switchTo(address, ptp, switching = true)) }
                        catch (failure: Throwable) { accepted.completeExceptionally(failure) }
                    }
                }
                assertTrue("Production transition must accept same host", accepted.get(10, TimeUnit.SECONDS))
                val preparedMs = SystemClock.elapsedRealtime() - started
                val rescueRequested = previousRegistration.observation.isRetired
                assertTrue("HID/SPP must reconnect with bounded existing retry", await(35_000) {
                    ConnectionManager.connectedAddress == address && ConnectionManager.currentSpp.phase == SppPhase.READY
                })
                val nextInput = checkNotNull(commands.captureHidDestination())
                val nextSpp = checkNotNull(SppController.captureTextDestination(address))
                assertEquals(address, nextInput.address)
                assertTrue("Old input owner must retire even when registration is reused", nextInput.generation > previousInput.generation)
                assertTrue("SPP must be a new session", nextSpp.generation > previousSpp.generation)
                if (rescueRequested) {
                    assertTrue("Rescue must produce a fresh registration", previousRegistration !== registration())
                    assertTrue("Unknown release requires proxy replacement", previousRegistration.observation.isConfirmed ||
                        previousProxy !== BluetoothController.hidProxy)
                    rescued++
                } else {
                    assertSame("Reused registration cannot silently be replaced", previousRegistration, registration())
                    assertSame(previousProxy, BluetoothController.hidProxy)
                    reused++
                }
                report("HID_SWITCH_PROBE_RESULT run=$run preparedMs=$preparedMs totalMs=${SystemClock.elapsedRealtime()-started} " +
                    "reuse=${!rescueRequested} rescueConfirmed=${previousRegistration.observation.isConfirmed} newInputOwner=true newSppOwner=true")
            }
            assertEquals(runs, reused + rescued)
            report("HID_SWITCH_PROBE_PASSED runs=$runs reusedRuns=$reused rescuedRuns=$rescued sameHostOnly=true " +
                "eventualReady=true firstAttemptSuccessNotAsserted=true noTextOrKeys=true")
        } finally {
            instrumentation.removeMonitor(monitor)
            try {
                if (activity != null) {
                    instrumentation.runOnMainSync { binding.bind() }
                    assertTrue("Cleanup must bind Service", await(8_000) { binding.isBound() })
                    instrumentation.runOnMainSync {
                        checkNotNull(binding.commands).shutdownConnection()
                        activity?.takeUnless { it.isDestroyed }?.finishAffinity()
                    }
                    assertTrue("Probe must clean up orderly", await(8_000) { prefs.getString("app_shutdown_v2", null) == "ORDERLY" })
                    assertEquals("RELEASED", prefs.getString("platform_release_v2", null))
                    report("HID_SWITCH_PROBE_CLEANUP ORDERLY/RELEASED")
                }
            } finally { instrumentation.runOnMainSync { binding.unbind() } }
        }
    }

    /** Separate RFCOMM reconnects from HID registration and Helper listener replacement. */
    @Test
    fun reconnectSppWithoutChangingHidRegistration() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires paired host; no input; opt in with sppProbe=1", args.getString("sppProbe") == "1")
        assumeBluetoothOn()
        val runs = (args.getString("sppProbeRuns") ?: "10").toInt()
        val pauseMs = (args.getString("sppProbePauseMs") ?: "0").toLong()
        require(runs in 1..20)
        require(pauseMs in 0L..3000L)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        val binding = BtServiceBinding(context.applicationContext)
        instrumentation.addMonitor(monitor)
        var activity: MainActivity? = null
        try {
            val command = "am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { report("SPP_PROBE_LAUNCH ${it.readText().trim()}") }
            activity = instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity
            assertTrue("MainActivity must launch", activity != null)
            instrumentation.runOnMainSync { binding.bind() }
            assertTrue("Baseline HID and SPP must be ready", await(35_000) {
                binding.isBound() && ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY
            })
            val commands = checkNotNull(binding.commands)
            val originalHid = checkNotNull(commands.captureHidDestination())
            val originalProxy = checkNotNull(BluetoothController.hidProxy)
            val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java).adapter)
            report("SPP_PROBE_BASELINE discovering=${adapter.isDiscovering} hidEpoch=${originalHid.generation} pauseMs=$pauseMs")
            repeat(runs) { run ->
                if (pauseMs > 0) SystemClock.sleep(pauseMs) // Experimental pacing only; product policy is unchanged.
                val previousSpp = checkNotNull(SppController.captureTextDestination(originalHid.address))
                val closed = CompletableFuture<Boolean>()
                val started = SystemClock.elapsedRealtime()
                instrumentation.runOnMainSync { SppController.disconnectWithResult { closed.complete(it) } }
                assertTrue("Actual socket cleanup must complete run=$run", closed.get(10, TimeUnit.SECONDS))
                assertNull("Prior readiness must be gone after cleanup", SppController.captureTextDestination(originalHid.address))
                assertEquals(originalHid, commands.captureHidDestination())
                assertSame(originalProxy, BluetoothController.hidProxy)
                val closedMs = SystemClock.elapsedRealtime() - started
                instrumentation.runOnMainSync { commands.sppConnect() }
                val ready = await(35_000) { ConnectionManager.currentSpp.phase == SppPhase.READY }
                report("SPP_PROBE_RESULT run=$run ready=$ready closeMs=$closedMs totalMs=${SystemClock.elapsedRealtime() - started} " +
                    "discovering=${adapter.isDiscovering} hidSame=${originalHid == commands.captureHidDestination()}")
                assertTrue("SPP must reconnect on the same HID registration run=$run", ready)
                val currentSpp = checkNotNull(SppController.captureTextDestination(originalHid.address))
                assertTrue("Must observe a fresh SPP owner, not stale READY", currentSpp.generation > previousSpp.generation)
                assertEquals(originalHid, commands.captureHidDestination())
                assertSame(originalProxy, BluetoothController.hidProxy)
            }
            report("SPP_PROBE_PASSED runs=$runs eventualReady=true firstAttemptSuccessNotAsserted=true unchangedHid=true noTextOrKeys=true")
        } finally {
            instrumentation.removeMonitor(monitor)
            try {
                if (activity != null) {
                    instrumentation.runOnMainSync { binding.bind() }
                    assertTrue("Cleanup must bind Service", await(8_000) { binding.isBound() })
                    instrumentation.runOnMainSync {
                        checkNotNull(binding.commands).shutdownConnection()
                        activity?.takeUnless { it.isDestroyed }?.finishAffinity()
                    }
                    val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                    assertTrue("Probe must clean up orderly", await(8_000) { prefs.getString("app_shutdown_v2", null) == "ORDERLY" })
                    report("SPP_PROBE_CLEANUP release=${prefs.getString("platform_release_v2", null)}")
                }
            } finally { instrumentation.runOnMainSync { binding.unbind() } }
        }
    }

    /** Uses the paired host but sends no text/keys. Check the actual release witness and marker. */
    @Test
    fun reregisterAndOrderlyShutdownObserveTheirOwnFalseCallbacks() {
        assumeTrue("Requires paired host; opt in with hidRelease=1",
            InstrumentationRegistry.getArguments().getString("hidRelease") == "1")
        assumeBluetoothOn()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        val binding = BtServiceBinding(context.applicationContext)
        val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
        instrumentation.addMonitor(monitor)
        var activity: MainActivity? = null
        var orderly = false
        fun currentRelease() = BluetoothController.javaClass.getDeclaredField("currentHidRelease")
            .apply { isAccessible = true }.get(BluetoothController) as BluetoothController.HidReleaseTarget
        try {
            val command = "am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { report("HID_RELEASE_LAUNCH ${it.readText().trim()}") }
            activity = instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity
            assertTrue("MainActivity must launch", activity != null)
            instrumentation.runOnMainSync { binding.bind() }
            assertTrue("Service must bind", await(8_000) { binding.isBound() })
            fun ready() = BluetoothController.isReadyForConnect &&
                ConnectionManager.state.value is ConnectionState.Connected &&
                ConnectionManager.currentSpp.phase == SppPhase.READY
            if (!await(35_000) { ready() }) {
                report("HID_RELEASE_INITIAL_EXPLICIT_RECOVERY no ready session")
                instrumentation.runOnMainSync { checkNotNull(binding.commands).reRegisterHidApp() }
                assertTrue("Explicit recovery must restore same-host readiness", await(35_000) { ready() })
            }
            lateinit var previous: BluetoothController.HidReleaseTarget
            val switched = CompletableFuture<Boolean>()
            instrumentation.runOnMainSync {
                previous = currentRelease()
                val commands = checkNotNull(binding.commands)
                val address = checkNotNull(BluetoothController.hostDevice).address
                // Use the product's SPP -> HID ordering, not a raw re-register over a live socket.
                commands.disconnectInOrder(true, address) { current ->
                    if (current) {
                        commands.reRegisterHidApp()
                        assertFalse("Re-register must immediately stop new input", BluetoothController.isReadyForConnect)
                        commands.connect(address)
                    }
                    switched.complete(current)
                }
            }
            assertTrue("Ordered SPP/HID disconnect must complete", switched.get(8, TimeUnit.SECONDS))
            // A second main-thread dispatch must remain possible while cleanup observes its callback.
            instrumentation.runOnMainSync { report("HID_RELEASE_MAIN_RESPONSIVE") }
            assertTrue("Re-registration must confirm false, then own a new ready callback", await(35_000) {
                previous.observation.isConfirmed && ready() && currentRelease() !== previous
            })
            report("HID_RELEASE_REREGISTER_CONFIRMED sameHost=true")
            lateinit var closing: BluetoothController.HidReleaseTarget
            instrumentation.runOnMainSync {
                closing = currentRelease()
                checkNotNull(binding.commands).shutdownConnection()
                activity?.finishAffinity()
            }
            assertTrue("Normal cleanup must finish orderly", await(8_000) {
                prefs.getString("app_shutdown_v2", null) == "ORDERLY"
            })
            orderly = true
            report("HID_RELEASE_SHUTDOWN marker=${prefs.getString("platform_release_v2", null)} callback=${closing.observation.isConfirmed}")
            assertTrue("Shutdown callback must survive normal owner invalidation", closing.observation.isConfirmed)
            assertEquals("RELEASED", prefs.getString("platform_release_v2", null))
        } finally {
            instrumentation.removeMonitor(monitor)
            try {
                if (!orderly && binding.isBound()) {
                    instrumentation.runOnMainSync {
                        checkNotNull(binding.commands).shutdownConnection()
                        activity?.takeUnless { it.isDestroyed }?.finishAffinity()
                    }
                    assertTrue("Cleanup must still finish orderly", await(8_000) {
                        prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                    })
                }
            } finally { instrumentation.runOnMainSync { binding.unbind() } }
        }
    }

    /** No desktop input or descriptor replacement: verify a ready registration survives no-op intent. */
    @Test
    fun matchingDescriptorDoesNotReregisterReadyHost() {
        assumeTrue("Requires paired host; opt in with hidDescriptor=1",
            InstrumentationRegistry.getArguments().getString("hidDescriptor") == "1")
        assumeBluetoothOn()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        val binding = BtServiceBinding(context.applicationContext)
        instrumentation.addMonitor(monitor)
        var activity: MainActivity? = null
        var original: Boolean? = null
        try {
            val command = "am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { report("DESCRIPTOR_LAUNCH ${it.readText().trim()}") }
            activity = instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity
            assertTrue("MainActivity must launch", activity != null)
            instrumentation.runOnMainSync { binding.bind() }
            assertTrue("Service must bind", await(8_000) { binding.isBound() })
            assertTrue("Owned descriptor and same-host HID/SPP must become ready", await(35_000) {
                BluetoothController.isReadyForConnect &&
                    ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY
            })
            instrumentation.runOnMainSync {
                val commands = checkNotNull(binding.commands)
                val descriptor = checkNotNull(BluetoothController.binder.registeredPtpMode)
                val proxy = BluetoothController.hidProxy
                val destination = checkNotNull(commands.captureHidDestination())
                original = BluetoothController.touchpadPtpMode
                repeat(3) { commands.ensureHidDescriptor() }
                assertEquals(destination, commands.captureHidDestination())
                commands.configureTouchpadMode(!descriptor)
                assertEquals(descriptor, BluetoothController.ptpDescriptorActive)
                assertNull("Mismatch must stop new HID input", commands.captureHidDestination())
                commands.configureTouchpadMode(descriptor)
                repeat(3) { commands.ensureHidDescriptor() }
                assertSame(proxy, BluetoothController.hidProxy)
                assertEquals("Matching intent must keep original input generation", destination, commands.captureHidDestination())
                assertTrue(BluetoothController.isReadyForConnect)
                report("DESCRIPTOR_NOOP_PASSED capturedPtp=$descriptor sameProxy=true sameInputOwner=true")
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            try {
                if (binding.isBound()) {
                    instrumentation.runOnMainSync {
                        original?.let { checkNotNull(binding.commands).configureTouchpadMode(it) }
                        checkNotNull(binding.commands).shutdownConnection()
                        activity?.takeUnless { it.isDestroyed }?.finishAffinity()
                    }
                    val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                    assertTrue("Service must perform orderly cleanup", await(8_000) {
                        prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                    })
                }
            } finally { instrumentation.runOnMainSync { binding.unbind() } }
        }
    }

    /** Opt-in diagnostic after a force-stop failure; never changes product retry intervals. */
    @Test
    fun probeExplicitReregistrationAfterPlatformRecoveryFailure() {
        assumeTrue("Requires the paired host; opt in with hidRecoveryProbe=1",
            InstrumentationRegistry.getArguments().getString("hidRecoveryProbe") == "1")
        assumeBluetoothOn()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        val binding = BtServiceBinding(instrumentation.targetContext.applicationContext)
        var activity: MainActivity? = null
        try {
            val command = "am start -W -n ${instrumentation.targetContext.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { report("RECOVERY_PROBE_LAUNCH ${it.readText().trim()}") }
            activity = instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity
            assertTrue("MainActivity must launch", activity != null)
            instrumentation.runOnMainSync { binding.bind() }
            assertTrue("Service must bind", await(8_000) { binding.isBound() })
            fun ready() = ConnectionManager.state.value is ConnectionState.Connected &&
                ConnectionManager.currentSpp.phase == SppPhase.READY
            val baseline = await(35_000) { ready() }
            report("RECOVERY_PROBE_BASELINE ready=$baseline")
            if (!baseline) {
                assertFalse("Rejected registration must not claim readiness", BluetoothController.binder.isHidAppRegistered)
                instrumentation.runOnMainSync { checkNotNull(binding.commands).reRegisterHidApp() }
                val recovered = await(35_000) { ready() }
                report("RECOVERY_PROBE_EXPLICIT_REREGISTRATION ready=$recovered")
                assertTrue("Explicit unregister/500ms/register must recover the same host", recovered)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            try {
                if (activity != null && binding.isBound()) {
                    instrumentation.runOnMainSync {
                        checkNotNull(binding.commands).shutdownConnection()
                        activity?.takeUnless { it.isDestroyed }?.finishAffinity()
                    }
                    val prefs = instrumentation.targetContext.getSharedPreferences(
                        BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                    assertTrue("Service must perform orderly cleanup", await(8_000) {
                        prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                    })
                }
            } finally { instrumentation.runOnMainSync { binding.unbind() } }
        }
    }

    /** Simulates cleanup still owning its barrier, without blocking a platform thread. */
    @Test
    fun commandsRemainDeferredUntilCleanupBarrierReleases() {
        assumeTrue("Requires a paired host and Helper; opt in with hidTiming=1",
            InstrumentationRegistry.getArguments().getString("hidTiming") == "1")
        assumeBluetoothOn()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val history = DeviceHistoryRepository(context)
        val address = checkNotNull(history.lastConnectedMac)
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        val binding = BtServiceBinding(context.applicationContext)
        val barrier = BluetoothRuntime.lifecycle
        val token = barrier.beginCleanup()
        var main: MainActivity? = null
        try {
            val command = "am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { Log.i(TAG, "COMMAND_LAUNCH ${it.readText().trim()}") }
            main = instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity
            assertTrue("MainActivity must launch", main != null)
            instrumentation.runOnMainSync { binding.bind() }
            assertTrue("The deferred Service must still bind", await(8_000) { binding.isBound() })
            instrumentation.runOnMainSync {
                val commands = checkNotNull(binding.commands)
                assertNull("Cleanup barrier must prevent proxy acquisition", BluetoothController.hidProxy)
                assertNull(commands.captureHidDestination())
                assertFalse(commands.sendHidReport(1, ByteArray(8)))
                assertFalse(commands.sppSendMediaKey("play_pause"))
                commands.sppDisconnect(userInitiated = true)
                commands.disconnectInOrder(true, address) { assertTrue(it) }
                commands.configureTouchpadMode(history.isPtpEnabled(address))
                assertTrue("Selection must be accepted as a deferred intent", commands.connect(address))
                commands.reRegisterHidApp()
                assertNull("Deferred commands must not bypass the barrier", BluetoothController.hidProxy)
            }
            report("COMMAND_BARRIER_DEFERRED input rejected; selection retained; no proxy acquired")
            barrier.finishCleanup(token)
            assertTrue("Releasing cleanup must initialize and replay the same host", await(35_000) {
                (ConnectionManager.state.value as? ConnectionState.Connected)?.address == address &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY
            })
            report("COMMAND_BARRIER_READY same-host HID/SPP after barrier release")
            if (InstrumentationRegistry.getArguments().getString("hidResponsive") == "1") {
                verifyResponsiveIdleSession(address)
            }
        } finally {
            barrier.finishCleanup(token)
            instrumentation.removeMonitor(monitor)
            try {
                instrumentation.runOnMainSync { binding.bind() }
                assertTrue("Cleanup must bind Service", await(8_000) { binding.isBound() })
                instrumentation.runOnMainSync {
                    checkNotNull(binding.commands).shutdownConnection()
                    main?.finishAffinity()
                }
                val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                assertTrue("Service must perform orderly cleanup", await(8_000) {
                    prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                })
                report("COMMAND_BARRIER_ORDERLY_CLEANUP_COMPLETED")
            } finally { instrumentation.runOnMainSync { binding.unbind() } }
        }
    }

    @Test
    fun compareReregistrationWaitOnPairedHost() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Requires a paired host and Helper; opt in with hidTiming=1",
            arguments.getString("hidTiming") == "1")
        assumeBluetoothOn()
        val waits = (arguments.getString("hidTimingSequence") ?: "500,0,500")
            .split(',').map { it.trim().toLong() }
        require(waits.isNotEmpty() && waits.all { it in 0L..500L })
        val runs = (arguments.getString("hidTimingRuns") ?: "3").toInt()
        require(runs in 1..10)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        val client = BtServiceBinding(instrumentation.targetContext.applicationContext)
        var activity: MainActivity? = null
        try {
            val command = "am start -W -n ${instrumentation.targetContext.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { Log.i(TAG, "TIMING_LAUNCH ${it.readText().trim()}") }
            activity = instrumentation.waitForMonitorWithTimeout(monitor, 35_000) as? MainActivity
            assertTrue("MainActivity must launch", activity != null)
            instrumentation.runOnMainSync { client.bind() }
            assertTrue("Baseline must have paired HID, SPP READY and Service binding", await(35_000) {
                client.isBound() && ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY
            })
            val address = (ConnectionManager.state.value as ConnectionState.Connected).address
            waits.forEachIndexed { phase, waitMs ->
                repeat(runs) { run ->
                    val started = CompletableFuture<Long>()
                    instrumentation.runOnMainSync {
                        checkNotNull(client.commands).disconnectInOrder(disableAutoPair = true, nextTargetAddress = address) { clean ->
                            try {
                                check(clean) { "SPP must close before HID re-registration" }
                                val startMs = SystemClock.elapsedRealtime()
                                report("TIMING_REQUEST phase=$phase run=$run waitMs=$waitMs")
                                checkNotNull(client.commands).reRegisterHidApp()
                                check(!BluetoothController.binder.isHidAppRegistered) {
                                    "Re-registration must clear readiness before measurement"
                                }
                                check(checkNotNull(client.commands).connect(address)) { "Pending connect must be accepted" }
                                started.complete(startMs)
                            } catch (failure: Throwable) {
                                started.completeExceptionally(failure)
                            }
                        }
                    }
                    val startMs = started.get(10, TimeUnit.SECONDS)
                    if (waitMs != 500L) {
                        assertTrue("Only change compatibility wait after actual unregister confirmation", await(5_000) {
                            pendingRegistrationPhase() == "REREGISTER_DELAY"
                        })
                        instrumentation.runOnMainSync { reschedulePendingRegister(waitMs) }
                    }
                    assertTrue("Registration readiness must return for phase=$phase run=$run", await(20_000) {
                        BluetoothController.binder.isHidAppRegistered
                    })
                    val registeredMs = SystemClock.elapsedRealtime() - startMs
                    assertTrue("Same paired host HID and SPP must reconnect for phase=$phase run=$run", await(35_000) {
                        (ConnectionManager.state.value as? ConnectionState.Connected)?.address == address &&
                            ConnectionManager.currentSpp.phase == SppPhase.READY
                    })
                    report("TIMING_RESULT phase=$phase run=$run waitMs=$waitMs " +
                        "registeredObservedMs=$registeredMs readyObservedMs=${SystemClock.elapsedRealtime() - startMs}")
                }
            }
            report("TIMING_ASSERTIONS_PASSED registration readiness and same-host HID/SPP; no text or pointer input")
        } finally {
            instrumentation.removeMonitor(monitor)
            try {
                if (activity != null) {
                    instrumentation.runOnMainSync { client.bind() }
                    assertTrue("Cleanup must bind Service", await(8_000) { client.isBound() })
                    instrumentation.runOnMainSync {
                        checkNotNull(client.commands).shutdownConnection()
                        activity?.takeUnless { it.isDestroyed }?.finishAffinity()
                    }
                    val prefs = instrumentation.targetContext.getSharedPreferences(
                        BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                    assertTrue("Service must perform orderly cleanup", await(8_000) {
                        prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                    })
                    assertEquals("ORDERLY", prefs.getString("app_shutdown_v2", null))
                    report("TIMING_ORDERLY_CLEANUP_COMPLETED")
                }
            } finally {
                instrumentation.runOnMainSync { client.unbind() }
            }
        }
    }

    @Test
    fun verifyDeviceManagerLifecycleOnPairedHost() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Requires a paired host and Helper; opt in with hidTiming=1",
            arguments.getString("hidTiming") == "1")
        assumeBluetoothOn()
        val scenarios = (arguments.getString("managerScenarios") ?: "normal,quickReturn,background,reselect")
            .split(',').map { it.trim() }
        require(scenarios.isNotEmpty() && scenarios.all {
            it in setOf("normal", "quickReturn", "background", "reselect")
        })
        val runs = (arguments.getString("hidTimingRuns") ?: "3").toInt()
        require(runs in 1..10)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val mainMonitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        val selectMonitor = Instrumentation.ActivityMonitor(SelectDeviceActivity::class.java.name, null, false)
        instrumentation.addMonitor(mainMonitor)
        val client = BtServiceBinding(instrumentation.targetContext.applicationContext)
        var main: MainActivity? = null
        var select: SelectDeviceActivity? = null
        try {
            val command = "am start -W -n ${instrumentation.targetContext.packageName}/io.github.daoheyan.btyport.SplashScreen"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { Log.i(TAG, "MANAGER_LAUNCH ${it.readText().trim()}") }
            main = instrumentation.waitForMonitorWithTimeout(mainMonitor, 35_000) as? MainActivity
            val activity = checkNotNull(main)
            instrumentation.runOnMainSync { client.bind() }
            assertTrue("Manager baseline must have paired HID, SPP READY and Service binding", await(35_000) {
                client.isBound() && ConnectionManager.state.value is ConnectionState.Connected &&
                    ConnectionManager.currentSpp.phase == SppPhase.READY
            })
            val address = (ConnectionManager.state.value as ConnectionState.Connected).address
            val coordinator = activity.javaClass.getDeclaredField("coordinator").apply { isAccessible = true }.get(activity)
            val open = coordinator.javaClass.getDeclaredMethod("showSelectDevice").apply { isAccessible = true }
            scenarios.forEach { scenario ->
                repeat(runs) { run ->
                    // waitForMonitorWithTimeout removes the monitor after each observation.
                    instrumentation.addMonitor(selectMonitor)
                    val startMs = SystemClock.elapsedRealtime()
                    report("MANAGER_CANDIDATE_REQUEST scenario=$scenario run=$run")
                    instrumentation.runOnMainSync { open.invoke(coordinator) }
                    select = instrumentation.waitForMonitorWithTimeout(selectMonitor, 8_000) as? SelectDeviceActivity
                    val opened = checkNotNull(select)
                    val openMs = SystemClock.elapsedRealtime() - startMs
                    var registeredAtOpen = false
                    instrumentation.runOnMainSync { registeredAtOpen = BluetoothController.binder.isHidAppRegistered }
                    if (scenario != "quickReturn") {
                        assertTrue("Manager must obtain focus", await(8_000) { opened.hasWindowFocus() })
                    }
                    if (scenario == "background") {
                        instrumentation.runOnMainSync { check(opened.moveTaskToBack(true)) }
                        assertTrue("Manager must stop in background", await(8_000) {
                            opened.lifecycle.currentState == Lifecycle.State.CREATED && !opened.hasWindowFocus()
                        })
                        assertTrue("Unmodified registration must complete while backgrounded", await(20_000) {
                            BluetoothController.binder.isHidAppRegistered
                        })
                        assertTrue("Manager must remain in background until explicitly resumed", await(2_000) {
                            !opened.hasWindowFocus() && opened.lifecycle.currentState == Lifecycle.State.CREATED
                        })
                        // Resume the existing task as a user would via Recents. MIUI blocks
                        // an app's startActivity from the background; do not change app permissions.
                        instrumentation.uiAutomation.adoptShellPermissionIdentity(
                            android.Manifest.permission.REORDER_TASKS,
                            "android.permission.START_ACTIVITIES_FROM_BACKGROUND")
                        try {
                            instrumentation.targetContext.getSystemService(ActivityManager::class.java)
                                .moveTaskToFront(opened.taskId, 0)
                        } finally {
                            instrumentation.uiAutomation.dropShellPermissionIdentity()
                        }
                        assertTrue("Same manager instance must resume", await(8_000) {
                            !opened.isDestroyed && opened.hasWindowFocus()
                        })
                    }
                    if (scenario == "reselect") {
                        instrumentation.runOnMainSync {
                            val paired = opened.findViewById<ListView>(R.id.listPaired)
                            val position = (0 until paired.adapter.count).first { index ->
                                val item = paired.adapter.getItem(index)
                                if (item.javaClass.simpleName != "Device") false
                                else (item.javaClass.getDeclaredField("bluetoothDevice").apply {
                                    isAccessible = true
                                }.get(item) as BluetoothDevice).address == address
                            }
                            check(paired.performItemClick(paired.adapter.getView(position, null, paired),
                                position, paired.adapter.getItemId(position)))
                        }
                    } else {
                        // Use the actual Back/result path, without a test-side reconnect request.
                        instrumentation.runOnMainSync { opened.onBackPressedDispatcher.onBackPressed() }
                    }
                    select = null
                    assertTrue("Returning from manager must resume MainActivity", await(8_000) { activity.hasWindowFocus() })
                    assertTrue("Product result handling must reconnect the same paired host and SPP", await(35_000) {
                        (ConnectionManager.state.value as? ConnectionState.Connected)?.address == address &&
                            ConnectionManager.currentSpp.phase == SppPhase.READY
                    })
                    report("MANAGER_CANDIDATE_RESULT scenario=$scenario run=$run " +
                        "openObservedMs=$openMs registeredAtOpen=$registeredAtOpen " +
                        "readyObservedMs=${SystemClock.elapsedRealtime() - startMs}")
                }
            }
            report("MANAGER_CANDIDATE_ASSERTIONS_PASSED actual APK lifecycle/result handling and same-host HID/SPP; registration timer unchanged")
        } finally {
            instrumentation.removeMonitor(mainMonitor)
            instrumentation.removeMonitor(selectMonitor)
            try {
                instrumentation.runOnMainSync { select?.finish() }
                if (main != null) {
                    instrumentation.runOnMainSync { client.bind() }
                    assertTrue("Cleanup must bind Service", await(8_000) { client.isBound() })
                    instrumentation.runOnMainSync {
                        checkNotNull(client.commands).shutdownConnection()
                        main?.takeUnless { it.isDestroyed }?.finishAffinity()
                    }
                    val prefs = instrumentation.targetContext.getSharedPreferences(
                        BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                    assertTrue("Service must perform orderly cleanup", await(8_000) {
                        prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                    })
                    report("MANAGER_TIMING_ORDERLY_CLEANUP_COMPLETED")
                }
            } finally { instrumentation.runOnMainSync { client.unbind() } }
        }
    }

    @SuppressLint("MissingPermission") // Opt-in paired-host tests require BLUETOOTH_CONNECT.
    private fun assumeBluetoothOn() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires Bluetooth enabled before starting a paired-host experiment",
            context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true)
    }

    /** Captures requests without sending input; checks the real handshake and idle PING/PONG. */
    private fun verifyResponsiveIdleSession(address: String) {
        val capabilities = checkNotNull(SppController.capabilities)
        assertTrue("Requires the responsive Helper candidate", capabilities.heartbeatDuringText)
        val request = checkNotNull(SppController.captureTextRequest("probe", address))
        assertEquals(1, request.chunks.size)
        val deadline = SystemClock.elapsedRealtime() + 16_000
        while (SystemClock.elapsedRealtime() < deadline) {
            assertEquals(SppPhase.READY, ConnectionManager.currentSpp.phase)
            val current = checkNotNull(SppController.captureTextRequest("probe", address))
            assertEquals(request.generation, current.generation)
            assertSame(request.sessionOutbox, current.sessionOutbox)
            SystemClock.sleep(100)
        }
        report("RESPONSIVE_IDLE_PASSED caps=${capabilities.bitmap.toInt() and 0xffff} " +
            "shortStaged=true sameSessionMs=16000; no text sent")
    }

    private fun report(message: String) {
        Log.i(TAG, message)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$message\n")
        })
    }

    /** Opt-in comparison: replace only the current coroutine deadline, preserving its phase. */
    private fun pendingRegistrationPhase(): String {
        val binder = BluetoothController.binder
        val recovery = checkNotNull(binder.javaClass.getDeclaredField("recovery").apply { isAccessible = true }.get(binder))
        val lock = checkNotNull(recovery.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(recovery))
        return synchronized(lock) {
            checkNotNull(recovery.javaClass.getDeclaredField("phase").apply { isAccessible = true }.get(recovery)).toString()
        }
    }

    private fun reschedulePendingRegister(waitMs: Long) {
        val binder = BluetoothController.binder
        val recovery = checkNotNull(binder.javaClass.getDeclaredField("recovery").apply { isAccessible = true }.get(binder))
        val lock = checkNotNull(recovery.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(recovery))
        synchronized(lock) {
            val phase = checkNotNull(recovery.javaClass.getDeclaredField("phase").apply { isAccessible = true }.get(recovery))
            check(phase.toString() == "REREGISTER_DELAY")
            recovery.javaClass.getDeclaredMethod("schedule", phase.javaClass, Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(recovery, phase, waitMs)
        }
    }

    private fun await(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            var satisfied = false
            instrumentation.runOnMainSync { satisfied = condition() }
            if (satisfied) return true
            SystemClock.sleep(10)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private companion object { const val TAG = "HidTimingDeviceTest" }
}
