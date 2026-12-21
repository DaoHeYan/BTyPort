package io.github.daoheyan.btyport

import android.app.Application
import android.util.Log
import io.github.daoheyan.btyport.spp.SppController
import io.github.daoheyan.btyport.connection.BluetoothController
import java.util.concurrent.atomic.AtomicBoolean

@Suppress("unused") // referenced from AndroidManifest android:name
class BTyPortApp : Application() {
    private val emergencyCleanupStarted = AtomicBoolean(false)

    companion object {
        var isForeground = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        CrashMarker.recordSessionStart(this)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: android.app.Activity) {
                started++
                isForeground = started > 0
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                started--
                isForeground = started > 0
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })

        // Best-effort cleanup hook，只蓋住未被捕捉的例外。SIGKILL / force-stop 時 process 直接死，
        // 任何 JVM-level callback 都不會跑；Android 也不走正常 JVM 結束，所以不裝
        // Runtime.addShutdownHook（App 從不呼叫 System.exit）。
        installUncaughtExceptionHandler()
    }

    private fun installUncaughtExceptionHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                Log.e("BTyPortApp", "uncaught exception, attempting bounded Bluetooth cleanup", throwable)
                attemptEmergencyShutdown()
            } catch (_: Throwable) {}
            // 把例外交回原本的 handler，讓系統照常 crash dialog / 重啟 process。
            // 不交回的話 process 會停在這裡卡死。
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun attemptEmergencyShutdown() {
        if (!emergencyCleanupStarted.compareAndSet(false, true)) return
        var cleanupToken: Long? = null
        // Crash cleanup never publishes ORDERLY/RELEASED. The worker requests SPP close
        // before forced HID cleanup; a blocked platform call cannot delay the crash handler.
        EmergencyShutdown.attempt(
            waitBudgetMs = 200,
            sppCloseBudgetMs = 100,
            markInterrupted = { CrashMarker.markInterrupted(this) },
            captureHidCleanup = {
                val resources = BluetoothController.prepareForShutdown()
                val cleanup: () -> Unit = {
                    BluetoothController.forceInstantDisconnectAndCleanup(resources)
                    Unit
                }
                cleanup
            },
            requestSppClose = { closed -> SppController.disconnectWithResult(closed) },
            onFinished = { cleanupToken?.let(BluetoothRuntime.lifecycle::finishCleanup) },
            // Acquiring the initialization/cleanup lock can itself wait on a platform call.
            // Keep it in the bounded worker, before marker invalidation and resource capture.
            beforeCleanup = { cleanupToken = BluetoothRuntime.lifecycle.beginCleanup() },
        )
    }
}
