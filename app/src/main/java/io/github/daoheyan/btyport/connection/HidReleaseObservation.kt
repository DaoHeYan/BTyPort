package io.github.daoheyan.btyport.connection

import kotlinx.coroutines.*

/** One registration's cleanup receiver, independent of the normal connection callback owner. */
internal class HidReleaseObservation(private val timeoutMs: Long = CALLBACK_TIMEOUT_MS) {
    enum class Result { CONFIRMED, REJECTED, TIMED_OUT, REASSERTED, EMERGENCY }
    private val lock = Any()
    private var retired = false
    private var armed = false
    private var lastStatus: Boolean? = null
    private var reasserted = false
    private var confirmed = false
    private var callbackDeadlineNanos = 0L
    private var emergency = false
    private val falseCallback = CompletableDeferred<Unit>()
    private var work: Deferred<Result>? = null

    fun retire() = synchronized(lock) { retired = true }
    val isRetired: Boolean get() = synchronized(lock) { retired }

    /** Retired callbacks never re-enter the connection state machine, including late true. */
    fun consumeStatus(registered: Boolean): Boolean = synchronized(lock) {
        if (!retired) return false
        if (armed) {
            lastStatus = registered
            if (registered) reasserted = true
            if (!registered && callbackDeadlineNanos - System.nanoTime() >= 0) falseCallback.complete(Unit)
        }
        true
    }

    val isConfirmed: Boolean get() = synchronized(lock) { confirmed && !reasserted }

    /** Crash cleanup cannot wait. Do not issue a second unregister over an active orderly one. */
    fun claimEmergency(): Boolean = synchronized(lock) {
        retired = true
        if (work != null || emergency) false else { emergency = true; true }
    }

    /** A process-owned operation survives cancellation of a Service or registration retry waiter. */
    fun request(scope: CoroutineScope, unregister: () -> Boolean): Deferred<Result> {
        val operation = synchronized(lock) {
            retired = true
            work ?: scope.async(start = CoroutineStart.LAZY) {
                withContext(NonCancellable) {
                    if (synchronized(lock) { emergency }) return@withContext Result.EMERGENCY
                    synchronized(lock) {
                        callbackDeadlineNanos = System.nanoTime() + timeoutMs * 1_000_000
                        armed = true
                    }
                    // A timeout only bounds callback observation, never a blocked platform call.
                    val accepted = unregister()
                    // The command return is not registration state. Some platforms return
                    // false even while delivering the owned completion callback. Keep the
                    // same bounded observation window before releasing/rebinding the proxy.
                    if (!awaitFalseWithinDeadline()) {
                        if (accepted) Result.TIMED_OUT else Result.REJECTED
                    }
                    else synchronized(lock) {
                        confirmed = lastStatus == false && !reasserted
                        if (confirmed) Result.CONFIRMED else Result.REASSERTED
                    }
                }
            }.also { work = it }
        }
        operation.start()
        return operation
    }

    private suspend fun awaitFalseWithinDeadline(): Boolean {
        if (falseCallback.isCompleted) return true
        val remaining = synchronized(lock) { callbackDeadlineNanos - System.nanoTime() }
        if (remaining <= 0) return false
        return withTimeoutOrNull((remaining + 999_999) / 1_000_000) { falseCallback.await(); true } == true
    }

    companion object { const val CALLBACK_TIMEOUT_MS = 2_000L }
}
