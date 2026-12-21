package io.github.daoheyan.btyport

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Process-death fallback only: never holds the default crash handler on a blocked platform call. */
internal object EmergencyShutdown {
    /**
     * True means the worker returned within budget, not that the platform confirmed release.
     * onFinished joins actual SPP completion and worker return; it may arrive after this call.
     */
    fun attempt(
        waitBudgetMs: Long,
        sppCloseBudgetMs: Long,
        markInterrupted: () -> Unit,
        captureHidCleanup: () -> (() -> Unit),
        requestSppClose: ((Boolean) -> Unit) -> Unit,
        onFinished: () -> Unit = {},
        beforeCleanup: () -> Unit = {},
    ): Boolean {
        val finished = CountDownLatch(1)
        val cleanupCompletion = BluetoothCleanupCompletion { onFinished() }
        val worker = Thread({
            try {
                beforeCleanup()
                markInterrupted()
                val cleanupHid = captureHidCleanup()
                val sppClosed = CountDownLatch(1)
                try { requestSppClose { clean ->
                    sppClosed.countDown()
                    cleanupCompletion.sppFinished(clean)
                } } catch (_: Throwable) {
                    // Allow best-effort HID, but do not fabricate an SPP completion.
                    sppClosed.countDown()
                }
                // A dying process cannot wait forever for socket close. Always submit SPP
                // first, then make the HID best-effort attempt after close or this deadline.
                sppClosed.await(sppCloseBudgetMs, TimeUnit.MILLISECONDS)
                cleanupHid()
            } catch (_: Throwable) {
                // The original fatal exception must still reach the system handler.
            } finally {
                // The crash handler stays bounded even if SPP has not returned. A live
                // process must still keep its initialization barrier until the late close.
                try { cleanupCompletion.hidFinished(false) } finally { finished.countDown() }
            }
        }, "BTyPort-emergency-cleanup")
        worker.isDaemon = true
        worker.start()
        return try {
            finished.await(waitBudgetMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
