package io.github.daoheyan.btyport

import android.os.Handler
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Teardown of one Service generation's captured transports. SPP closes first (RFCOMM must be
 * released before the ACL can drop); HID cleanup then runs on the captured handles. When SPP
 * has not returned by the deadline, HID cleanup starts anyway, but completion still waits for
 * both actual returns: a platform call that may still be blocked never lets the Service
 * publish RUNNING or STOPPED. [onFinished] runs once; true only if both were clean.
 */
internal class ShutdownSequence(
    private val handler: Handler,
    private val scope: CoroutineScope,
    private val timeoutMs: Long,
    private val closeSpp: (onClosed: (Boolean) -> Unit) -> Unit,
    private val cleanupHid: suspend () -> Boolean,
    onFinished: (platformReleased: Boolean) -> Unit,
) {
    private val hidCleanupStarted = AtomicBoolean(false)
    private val timeout = Runnable {
        Log.w(TAG, "Bluetooth cleanup exceeded shutdown deadline")
        startHidCleanup(sppClean = false)
    }
    // BluetoothCleanupCompletion is the single exactly-once completion owner.
    private val completion = BluetoothCleanupCompletion { released ->
        handler.removeCallbacks(timeout)
        onFinished(released)
    }

    fun start() {
        handler.postDelayed(timeout, timeoutMs)
        try {
            closeSpp { sppClean ->
                completion.sppFinished(sppClean)
                startHidCleanup(sppClean)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Could not start SPP shutdown", e)
            // An exception does not confirm that outstanding SPP resources have returned.
            startHidCleanup(sppClean = false)
        }
    }

    private fun startHidCleanup(sppClean: Boolean) {
        if (!hidCleanupStarted.compareAndSet(false, true)) return
        scope.launch {
            val hidReleased = try {
                cleanupHid()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "HID shutdown failed", e)
                false
            }
            // Only a matching false callback plus completed platform calls proves release.
            // Rejection/timeout remains ORDERLY / UNKNOWN after actual cleanup returns.
            completion.hidFinished(clean = sppClean && hidReleased)
        }
    }

    private companion object { const val TAG = "BluetoothService" }
}
