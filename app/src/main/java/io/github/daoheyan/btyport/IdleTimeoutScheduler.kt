package io.github.daoheyan.btyport

import android.os.Handler

/** Only controls idle scheduling; explicit shutdown and radio cleanup do not depend on it. */
internal class IdleTimeoutScheduler(
    private val handler: Handler,
    private val idleRunnable: Runnable,
    private val isRunning: () -> Boolean,
    private val keepConnection: () -> Boolean,
) {
    fun canExpire(): Boolean = isRunning() && !keepConnection()

    @Synchronized
    fun reset() {
        handler.removeCallbacks(idleRunnable)
        if (canExpire()) handler.postDelayed(idleRunnable, IDLE_TIMEOUT_MS)
    }

    private companion object {
        const val IDLE_TIMEOUT_MS = 180_000L
    }
}
