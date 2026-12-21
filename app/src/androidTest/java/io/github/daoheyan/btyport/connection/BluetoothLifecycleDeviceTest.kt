package io.github.daoheyan.btyport.connection

import android.app.Instrumentation
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicitly opted-in real-device radio tests. No text, keys, pointer reports or re-pairing. */
@android.annotation.SuppressLint("MissingPermission")
@RunWith(AndroidJUnit4::class)
class BluetoothLifecycleDeviceTest {
    @Test fun startWithBluetoothOffThenEnable() = runScenario(cold = true)
    @Test fun connectedHostSurvivesBluetoothRestart() = runScenario(cold = false)

    private fun runScenario(cold: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("bluetoothLifecycle") == if (cold) "cold" else "connected")
        val context = instrumentation.targetContext
        val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java).adapter)
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun report(message: String) = instrumentation.sendStatus(2, Bundle().apply {
            putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nLIFECYCLE cold=$cold $message\n")
        })
        fun await(timeout: Long, condition: () -> Boolean): Boolean {
            val deadline = SystemClock.elapsedRealtime() + timeout
            do {
                var ready = false
                instrumentation.runOnMainSync { ready = condition() }
                if (ready) return true
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < deadline)
            return false
        }
        fun connected(): Boolean {
            val hid = BluetoothController.hidProxy ?: return false
            val host = BluetoothController.hostDevice ?: return false
            return host.address == BluetoothController.lastConnectedAddress &&
                BluetoothController.isReadyForConnect && hid.getConnectionState(host) == BluetoothProfile.STATE_CONNECTED
        }
        fun state() = "adapter=${adapter.state} radioReady=${BluetoothController.hidRadioReady} " +
            "proxy=${BluetoothController.hidProxy != null} registered=${BluetoothController.binder.isHidAppRegistered} " +
            "host=${BluetoothController.hostDevice != null} pid=${shell("pidof com.android.bluetooth")}"

        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        var activity: MainActivity? = null
        val binding = BtServiceBinding(context.applicationContext)
        try {
            assertTrue("Wrong initial radio state", if (cold) adapter.state == BluetoothAdapter.STATE_OFF else adapter.isEnabled)
            shell("am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen")
            activity = instrumentation.waitForMonitorWithTimeout(monitor, 20_000) as? MainActivity
            assertTrue("MainActivity must launch", activity != null)
            instrumentation.runOnMainSync { binding.bind() }
            assertTrue("Service must bind", await(8_000) { binding.isBound() })
            report("APP_LAUNCHED ${state()}")
            if (cold) {
                assertTrue("Radio must stay OFF until user action", adapter.state == BluetoothAdapter.STATE_OFF)
                assertTrue("OFF must not be HID-ready", !BluetoothController.hidRadioReady)
                shell("svc bluetooth enable")
                assertTrue("Radio must reach ON", await(20_000) { adapter.isEnabled })
            }
            val ready = await(30_000, ::connected)
            report("INITIAL_RESULT ready=$ready ${state()}")
            assertTrue("Expected HID connection", ready)
            if (!cold) repeat(3) { round ->
                shell("svc bluetooth disable")
                assertTrue("Radio must reach OFF", await(20_000) { adapter.state == BluetoothAdapter.STATE_OFF })
                report("OFF round=${round + 1} ${state()}")
                shell("svc bluetooth enable")
                assertTrue("Radio must reach ON", await(20_000) { adapter.isEnabled })
                val restored = await(30_000, ::connected)
                report("ROUND round=${round + 1} ready=$restored ${state()}")
                assertTrue("HID must reconnect after radio restart", restored)
            }
        } finally {
            if (!adapter.isEnabled) { shell("svc bluetooth enable"); await(20_000) { adapter.isEnabled } }
            if (binding.isBound()) {
                instrumentation.runOnMainSync { checkNotNull(binding.commands).shutdownConnection() }
                val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
                val finished = await(10_000) {
                    BluetoothController.hidProxy == null && prefs.getString("app_shutdown_v2", null) == "ORDERLY"
                }
                report("CLEANUP finished=$finished ${state()}")
                assertTrue("Orderly cleanup must complete", finished)
            }
            instrumentation.runOnMainSync { activity?.finishAffinity(); binding.unbind() }
            instrumentation.removeMonitor(monitor)
        }
    }
}
