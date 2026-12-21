package io.github.daoheyan.btyport.receiver.ime

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Synchronous boundary used by the blocking SPP session.
 *
 * Remote input is never retained for later replay. Work still queued at the deadline
 * is cancelled; if commitText already claimed the irreversible operation, the result
 * is explicitly indeterminate and is never retried.
 */
object ImeEditorBridge {
    private const val DELIVERY_TIMEOUT_MILLIS = 1_000L

    /** commitText cost grows with length; 256 KiB of staged text gets about 5 seconds. */
    private const val CHARS_PER_EXTRA_MILLI = 64

    internal fun deliveryTimeoutMillis(length: Int): Long =
        DELIVERY_TIMEOUT_MILLIS + length / CHARS_PER_EXTRA_MILLI

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val activeEndpoint = AtomicReference<Endpoint?>()

    /** Bind one staged transaction to the endpoint and editor present at TEXT_BEGIN. */
    fun captureTarget(isAuthorized: () -> Boolean = { true }): (String) -> DeliveryResult {
        val endpoint = activeEndpoint.get()
        val expectedEpoch = endpoint?.currentEpoch() ?: 0L
        return { text -> deliverText(text, endpoint, expectedEpoch, isAuthorized) }
    }

    /** Bind one edit-key command to the endpoint and editor present on arrival. */
    fun captureEditTarget(isAuthorized: () -> Boolean = { true }): (Byte, Int) -> DeliveryResult {
        val endpoint = activeEndpoint.get()
        val expectedEpoch = endpoint?.currentEpoch() ?: 0L
        return { action, count -> deliverEdit(action, count, endpoint, expectedEpoch, isAuthorized) }
    }

    private fun deliverText(
        text: String,
        capturedEndpoint: Endpoint?,
        expectedEpoch: Long,
        isAuthorized: () -> Boolean,
    ): DeliveryResult {
        val sanitizedText = when (val result = IncomingTextSanitizer.sanitize(text)) {
            is IncomingTextSanitizer.Result.Accepted -> result.text
            is IncomingTextSanitizer.Result.Rejected -> {
                return if (result.reason == IncomingTextSanitizer.RejectionReason.TOO_LONG) {
                    DeliveryResult.TEXT_TOO_LONG
                } else {
                    DeliveryResult.INVALID_TEXT
                }
            }
        }
        return dispatchToEndpoint(
            capturedEndpoint = capturedEndpoint,
            expectedEpoch = expectedEpoch,
            isAuthorized = isAuthorized,
            timeoutMillis = deliveryTimeoutMillis(sanitizedText.length),
        ) { endpoint, attempt ->
            endpoint.deliverOnMain(sanitizedText, expectedEpoch, attempt)
        }
    }

    private fun deliverEdit(
        action: Byte,
        count: Int,
        capturedEndpoint: Endpoint?,
        expectedEpoch: Long,
        isAuthorized: () -> Boolean,
    ): DeliveryResult = dispatchToEndpoint(
        capturedEndpoint = capturedEndpoint,
        expectedEpoch = expectedEpoch,
        isAuthorized = isAuthorized,
        timeoutMillis = DELIVERY_TIMEOUT_MILLIS,
    ) { endpoint, attempt ->
        endpoint.deliverEditOnMain(action, count, expectedEpoch, attempt)
    }

    private fun dispatchToEndpoint(
        capturedEndpoint: Endpoint?,
        expectedEpoch: Long,
        isAuthorized: () -> Boolean,
        timeoutMillis: Long,
        onMain: (Endpoint, DeliveryAttempt) -> DeliveryResult,
    ): DeliveryResult {
        val endpoint = capturedEndpoint ?: return DeliveryResult.BRIDGE_UNAVAILABLE
        if (
            activeEndpoint.get() !== endpoint || endpoint.currentEpoch() != expectedEpoch ||
            !isAuthorized()
        ) return DeliveryResult.STALE_EDITOR
        val attempt = DeliveryAttempt()

        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (activeEndpoint.get() !== endpoint || !isAuthorized()) return DeliveryResult.STALE_EDITOR
            return onMain(endpoint, attempt)
        }

        val task = FutureTask {
            if (attempt.isCancelled || activeEndpoint.get() !== endpoint || !isAuthorized()) {
                DeliveryResult.STALE_EDITOR
            } else {
                onMain(endpoint, attempt)
            }
        }

        if (!mainHandler.post(task)) return DeliveryResult.BRIDGE_UNAVAILABLE

        return try {
            task.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            if (cancelLateDelivery(endpoint, expectedEpoch, attempt, task)) {
                DeliveryResult.DELIVERY_TIMEOUT
            } else {
                // The input operation already claimed the irreversible commit. It may
                // finish after our bounded wait, so never describe it as dropped.
                DeliveryResult.DELIVERY_INDETERMINATE
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            if (cancelLateDelivery(endpoint, expectedEpoch, attempt, task)) {
                DeliveryResult.DELIVERY_INTERRUPTED
            } else {
                DeliveryResult.DELIVERY_INDETERMINATE
            }
        } catch (_: ExecutionException) {
            DeliveryResult.INPUT_CONNECTION_REJECTED
        }
    }

    internal fun attach(endpoint: Endpoint) {
        activeEndpoint.set(endpoint)
    }

    internal fun detach(endpoint: Endpoint) {
        activeEndpoint.compareAndSet(endpoint, null)
    }

    private fun cancelLateDelivery(
        endpoint: Endpoint,
        expectedEpoch: Long,
        attempt: DeliveryAttempt,
        task: FutureTask<DeliveryResult>,
    ): Boolean {
        if (!attempt.cancelBeforeCommit()) return false
        endpoint.invalidateEpoch(expectedEpoch)
        task.cancel(false)
        mainHandler.removeCallbacks(task)
        return true
    }

    internal interface Endpoint {
        fun currentEpoch(): Long

        /** Must invalidate [expectedEpoch] atomically when it is still current. */
        fun invalidateEpoch(expectedEpoch: Long)

        /** Called on the main thread only. */
        fun deliverOnMain(
            text: String,
            expectedEpoch: Long,
            attempt: DeliveryAttempt,
        ): DeliveryResult

        /** Called on the main thread only. */
        fun deliverEditOnMain(
            action: Byte,
            count: Int,
            expectedEpoch: Long,
            attempt: DeliveryAttempt,
        ): DeliveryResult = DeliveryResult.UNSUPPORTED_EDITOR
    }
}

/** Atomic boundary between cancellable queue work and irreversible commitText. */
class DeliveryAttempt internal constructor() {
    private val state = AtomicInteger(PENDING)

    internal val isCancelled: Boolean
        get() = state.get() == CANCELLED

    internal fun claimCommit(): Boolean = state.compareAndSet(PENDING, COMMITTING)

    internal fun cancelBeforeCommit(): Boolean = state.compareAndSet(PENDING, CANCELLED)

    private companion object {
        const val PENDING = 0
        const val COMMITTING = 1
        const val CANCELLED = 2
    }
}
