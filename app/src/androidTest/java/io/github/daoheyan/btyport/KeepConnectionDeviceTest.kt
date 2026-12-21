package io.github.daoheyan.btyport

import android.annotation.SuppressLint
import android.app.Instrumentation
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.appcompat.widget.SwitchCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.connection.BluetoothController
import io.github.daoheyan.btyport.ui.SettingsActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** Opt-in: changes only the debug app preference, and briefly cycles the Bluetooth radio. */
@SuppressLint("MissingPermission")
@RunWith(AndroidJUnit4::class)
class KeepConnectionDeviceTest {
    @Test fun settingsToggleRadioOffAndExplicitExit() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Radio cycling requires keepConnectionProbe=1",
            InstrumentationRegistry.getArguments().getString("keepConnectionProbe") == "1")
        assumeTrue(Build.VERSION.SDK_INT >= 29) // Handler.hasCallbacks
        val context = instrumentation.targetContext
        val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java).adapter)
        assumeTrue("Start with Bluetooth enabled", adapter.isEnabled)
        val prefs = context.getSharedPreferences("connection_retention", Context.MODE_PRIVATE)
        val key = "keep_connection_enabled"
        val hadPreference = prefs.contains(key)
        val original = prefs.getBoolean(key, false)
        val binder = AtomicReference<BluetoothService.LocalBinder?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                binder.set(service as BluetoothService.LocalBinder)
            }
            override fun onServiceDisconnected(name: ComponentName?) { binder.set(null) }
        }
        var bound = false
        var main: MainActivity? = null
        var settings: SettingsActivity? = null

        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
        fun await(timeoutMs: Long = 10_000, condition: () -> Boolean): Boolean {
            val end = SystemClock.elapsedRealtime() + timeoutMs
            do {
                var result = false
                instrumentation.runOnMainSync { result = condition() }
                if (result) return true
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < end)
            return false
        }
        fun service(): BluetoothService {
            val localBinder = checkNotNull(binder.get())
            val outer = localBinder.javaClass.declaredFields.single { it.type == BluetoothService::class.java }
            outer.isAccessible = true
            return outer.get(localBinder) as BluetoothService
        }
        fun running(service: BluetoothService): Boolean =
            service.javaClass.getDeclaredMethod("isRunning").apply { isAccessible = true }.invoke(service) as Boolean
        fun idleScheduled(service: BluetoothService): Boolean {
            val handler = service.javaClass.getDeclaredField("idleHandler").apply { isAccessible = true }.get(service) as Handler
            val idle = service.javaClass.getDeclaredField("idleRunnable").apply { isAccessible = true }.get(service) as Runnable
            return handler.hasCallbacks(idle)
        }

        try {
            prefs.edit().remove(key).commit()
            // MIUI may block direct background starts of the unexported settings Activity.
            // Enter through the exported launcher, then launch settings from the foreground app.
            val mainMonitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
            instrumentation.addMonitor(mainMonitor)
            shell("am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen")
            main = instrumentation.waitForMonitorWithTimeout(mainMonitor, 30_000) as? MainActivity
            instrumentation.removeMonitor(mainMonitor)
            assertTrue("Main screen must launch", main != null)
            val settingsMonitor = Instrumentation.ActivityMonitor(SettingsActivity::class.java.name, null, false)
            instrumentation.addMonitor(settingsMonitor)
            instrumentation.runOnMainSync { checkNotNull(main).startActivity(Intent(context, SettingsActivity::class.java)) }
            settings = instrumentation.waitForMonitorWithTimeout(settingsMonitor, 15_000) as? SettingsActivity
            instrumentation.removeMonitor(settingsMonitor)
            assertTrue("Settings must launch", settings != null)
            instrumentation.runOnMainSync {
                bound = context.bindService(Intent(context, BluetoothService::class.java), connection, Context.BIND_AUTO_CREATE)
            }
            assertTrue("Service must bind", bound && await { binder.get() != null })
            val service = service()
            assertTrue("Service must initialize", await { running(service) })
            assertTrue("Default-off mode must schedule the idle timeout", await { idleScheduled(service) })
            val toggle = checkNotNull(settings).findViewById<SwitchCompat>(R.id.switchKeepConnection)
            assertFalse("Preference begins disabled", toggle.isChecked)

            instrumentation.runOnMainSync { toggle.performClick() }
            assertTrue("Enabling must cancel the queued timeout", await {
                KeepConnectionPreferences.isEnabled(context) && !idleScheduled(service)
            })
            instrumentation.runOnMainSync { toggle.performClick() }
            assertTrue("Disabling must schedule a new timeout", await {
                !KeepConnectionPreferences.isEnabled(context) && idleScheduled(service)
            })
            instrumentation.runOnMainSync { toggle.performClick() }
            assertTrue("Keep connection must be enabled before the radio test", await {
                KeepConnectionPreferences.isEnabled(context) && !idleScheduled(service)
            })

            assertTrue("HID proxy must be present before cycling the radio", await(20_000) {
                BluetoothController.hidProxy != null
            })
            shell("svc bluetooth disable")
            assertTrue("Bluetooth must reach OFF", await(20_000) { adapter.state == BluetoothAdapter.STATE_OFF })
            assertTrue("Radio-off cleanup must detach HID even when retention is enabled", await {
                !BluetoothController.hidRadioReady && BluetoothController.hidProxy == null
            })
            assertTrue("Radio-off must not secretly rearm idle", !idleScheduled(service))

            instrumentation.runOnMainSync { checkNotNull(binder.get()).commands.shutdownConnection() }
            assertTrue("Explicit exit must begin shutdown while retention is enabled", await {
                !running(service) && !idleScheduled(service)
            })
            assertTrue("Explicit exit must finish the existing cleanup sequence", await(20_000) {
                service.stoppedByRuntime && !BluetoothRuntime.lifecycle.isClosing()
            })
        } finally {
            if (!adapter.isEnabled) {
                shell("svc bluetooth enable")
                await(20_000) { adapter.isEnabled }
            }
            instrumentation.runOnMainSync {
                binder.get()?.commands?.shutdownConnection()
                if (bound) context.unbindService(connection)
                settings?.finish()
                main?.finishAffinity()
            }
            prefs.edit().apply { if (hadPreference) putBoolean(key, original) else remove(key) }.commit()
        }
    }
}
