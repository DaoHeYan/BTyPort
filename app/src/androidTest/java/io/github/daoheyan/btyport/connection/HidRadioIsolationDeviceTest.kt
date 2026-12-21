package io.github.daoheyan.btyport.connection

import android.app.Instrumentation
import android.bluetooth.*
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.DescriptorCollection
import io.github.daoheyan.btyport.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Opt-in isolated platform probe. Turns the radio off/on; sends no reports or text. */
@android.annotation.SuppressLint("MissingPermission")
@RunWith(AndroidJUnit4::class)
class HidRadioIsolationDeviceTest {
    @Test fun directHidRegistrationAcrossRadioRestartWithoutAppRecovery() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Radio cycling requires explicit opt-in radioIsolation=1", args.getString("radioIsolation") == "1")
        val rounds = (args.getString("radioRounds") ?: "2").toInt().also { require(it in 1..4) }
        val context = instrumentation.targetContext
        val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java).adapter)
        assumeTrue("Start with Bluetooth on", adapter.isEnabled)
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun report(message: String) {
            Log.i("HidRadioIsolation", message)
            instrumentation.sendStatus(2, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$message\n") })
        }
        fun waitFor(timeout: Long, condition: () -> Boolean): Boolean {
            val deadline = SystemClock.elapsedRealtime() + timeout
            do {
                if (condition()) return true
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < deadline)
            return false
        }

        // Keep the Activity foreground for Android's HID importance requirement, but stop
        // the production Service and its receivers/retry machine before the direct probe.
        val monitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        shell("am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen")
        val activity = instrumentation.waitForMonitorWithTimeout(monitor, 20_000) as? MainActivity
        instrumentation.removeMonitor(monitor)
        assertTrue("Activity must launch", activity != null)
        val binding = BtServiceBinding(context.applicationContext)
        instrumentation.runOnMainSync { binding.bind() }
        assertTrue("Service must bind", waitFor(8_000) { binding.isBound() })
        instrumentation.runOnMainSync { checkNotNull(binding.commands).shutdownConnection() }
        val prefs = context.getSharedPreferences(BluetoothController.PREFS_NAME, Context.MODE_PRIVATE)
        assertTrue("Production cleanup must finish before isolation", waitFor(8_000) {
            prefs.getString("app_shutdown_v2", null) == "ORDERLY" && BluetoothController.hidProxy == null
        })
        instrumentation.runOnMainSync { binding.unbind() }

        val proxy = AtomicReference<BluetoothHidDevice?>()
        val appRegistered = AtomicBoolean()
        val releaseCallback = AtomicBoolean()
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, value: BluetoothProfile?) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    proxy.set(value as BluetoothHidDevice)
                    report("ISOLATION_PROXY_CONNECTED")
                }
            }
            override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.HID_DEVICE) { proxy.set(null); report("ISOLATION_PROXY_DISCONNECTED") }
            }
        }
        val callback = object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(device: BluetoothDevice?, registered: Boolean) {
                appRegistered.set(registered)
                if (!registered) releaseCallback.set(true)
                report("ISOLATION_APP_STATUS registered=$registered")
            }
        }
        var retainedProxy: BluetoothHidDevice? = null
        val turningOffReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) != BluetoothAdapter.STATE_TURNING_OFF) return
                val hid = proxy.get() ?: return
                Thread {
                    val accepted = hid.unregisterApp()
                    report("ISOLATION_TURNING_OFF_RELEASE returned=$accepted")
                }.start()
            }
        }
        val releaseOnTurningOff = args.getString("radioReleaseTurningOff") == "1"
        if (releaseOnTurningOff) context.registerReceiver(turningOffReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        try {
            instrumentation.runOnMainSync { adapter.getProfileProxy(context, listener, BluetoothProfile.HID_DEVICE) }
            assertTrue("Direct proxy must bind", waitFor(8_000) { proxy.get() != null })
            repeat(rounds + 1) { round ->
                if (round > 0) {
                    if (args.getString("radioReleaseFirst") == "1") {
                        releaseCallback.set(false)
                        val accepted = checkNotNull(proxy.get()).unregisterApp()
                        val confirmed = waitFor(3_000) { releaseCallback.get() }
                        report("ISOLATION_PRE_RADIO_RELEASE returned=$accepted confirmed=$confirmed")
                        assertTrue("Pre-radio release must be confirmed", confirmed)
                    }
                    val before = shell("pidof com.android.bluetooth")
                    shell("svc bluetooth disable")
                    assertTrue("Radio must turn off", waitFor(20_000) { adapter.state == BluetoothAdapter.STATE_OFF })
                    proxy.set(null)
                    shell("svc bluetooth enable")
                    assertTrue("Radio must turn on", waitFor(20_000) { adapter.state == BluetoothAdapter.STATE_ON })
                    report("ISOLATION_RADIO round=$round beforePid=$before afterPid=${shell("pidof com.android.bluetooth")}")
                    assertTrue("Retained framework binding must reconnect", waitFor(8_000) { proxy.get() != null })
                }
                val hid = checkNotNull(proxy.get()).also { retainedProxy = it }
                appRegistered.set(false)
                var accepted = false
                instrumentation.runOnMainSync {
                    accepted = hid.registerApp(BluetoothHidDeviceAppSdpSettings("HID isolation", "Direct probe", "BTyPort",
                        BluetoothHidDevice.SUBCLASS1_COMBO, DescriptorCollection.MOUSE_KEYBOARD_COMBO),
                        null, null, java.util.concurrent.Executor { instrumentation.runOnMainSync(it) }, callback)
                }
                val ready = waitFor(8_000) { appRegistered.get() }
                report("ISOLATION_REGISTER round=$round returned=$accepted callbackReady=$ready appRecovery=false")
                assertTrue("Direct platform registration failed round=$round (no App recovery involved)", ready)
            }
        } finally {
            if (releaseOnTurningOff) context.unregisterReceiver(turningOffReceiver)
            if (!adapter.isEnabled) { shell("svc bluetooth enable"); waitFor(20_000) { adapter.isEnabled } }
            val hid = proxy.get() ?: retainedProxy
            if (hid != null) {
                releaseCallback.set(false)
                val accepted = hid.unregisterApp()
                val released = waitFor(3_000) { releaseCallback.get() }
                report("ISOLATION_CLEANUP accepted=$accepted callbackReleased=$released")
                adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
            }
            instrumentation.runOnMainSync { activity?.finishAffinity() }
        }
    }
}
