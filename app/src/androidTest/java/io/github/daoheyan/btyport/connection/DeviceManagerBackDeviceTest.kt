package io.github.daoheyan.btyport.connection

import android.annotation.SuppressLint
import android.app.Instrumentation
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.daoheyan.btyport.MainActivity
import io.github.daoheyan.btyport.SelectDeviceActivity
import io.github.daoheyan.btyport.device.DeviceHistoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the real Back/result path without connecting to a real host or sending input. */
@SuppressLint("MissingPermission")
@RunWith(AndroidJUnit4::class)
class DeviceManagerBackDeviceTest {
    @Test fun backResubmitsSavedTargetWhileHidIsUnavailable() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Radio cycling requires deviceManagerBackProbe=1",
            InstrumentationRegistry.getArguments().getString("deviceManagerBackProbe") == "1")
        val context = instrumentation.targetContext
        val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java).adapter)
        assumeTrue("Start with Bluetooth enabled", adapter.isEnabled)
        val history = DeviceHistoryRepository(context)
        val savedTarget = history.lastConnectedMac
        val syntheticTarget = "02:00:00:00:00:11"
        val mainMonitor = Instrumentation.ActivityMonitor(MainActivity::class.java.name, null, false)
        val selectMonitor = Instrumentation.ActivityMonitor(SelectDeviceActivity::class.java.name, null, false)
        val binding = BtServiceBinding(context.applicationContext)
        var main: MainActivity? = null
        var selection: SelectDeviceActivity? = null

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

        try {
            // Keeping the radio off means the synthetic address cannot cause a real connection.
            shell("svc bluetooth disable")
            assertTrue("Bluetooth must reach OFF", await(20_000) { adapter.state == BluetoothAdapter.STATE_OFF })
            instrumentation.addMonitor(mainMonitor)
            shell("am start -W -n ${context.packageName}/io.github.daoheyan.btyport.SplashScreen")
            main = instrumentation.waitForMonitorWithTimeout(mainMonitor, 30_000) as? MainActivity
            assertTrue("Main screen must launch", main != null)
            instrumentation.runOnMainSync { binding.bind() }
            assertTrue("Service must bind", await { binding.isBound() })

            val coordinator = checkNotNull(main).javaClass.getDeclaredField("coordinator")
                .apply { isAccessible = true }.get(main)
            val open = coordinator.javaClass.getDeclaredMethod("showSelectDevice").apply { isAccessible = true }
            instrumentation.addMonitor(selectMonitor)
            instrumentation.runOnMainSync { open.invoke(coordinator) }
            selection = instrumentation.waitForMonitorWithTimeout(selectMonitor, 15_000) as? SelectDeviceActivity
            assertTrue("Device manager must open", selection != null)

            instrumentation.runOnMainSync {
                // Supply a saved target only after opening the manager, so startup auto-connect
                // cannot satisfy the assertion below on its own.
                history.lastConnectedMac = syntheticTarget
                checkNotNull(selection).onBackPressedDispatcher.onBackPressed()
            }
            selection = null
            assertTrue("Back must submit the saved target, even before HID is ready", await {
                BluetoothController.pendingConnectAddress == syntheticTarget && BluetoothController.autoPairFlag
            })
            assertEquals(syntheticTarget, BluetoothController.lastConnectedAddress)
        } finally {
            instrumentation.removeMonitor(mainMonitor)
            instrumentation.removeMonitor(selectMonitor)
            instrumentation.runOnMainSync {
                selection?.finish()
                binding.commands?.shutdownConnection()
                main?.finishAffinity()
            }
            await { BluetoothController.pendingConnectAddress == null }
            history.lastConnectedMac = savedTarget
            instrumentation.runOnMainSync { binding.unbind() }
            if (!adapter.isEnabled) {
                shell("svc bluetooth enable")
                await(20_000) { adapter.isEnabled }
            }
        }
    }
}
