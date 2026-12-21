package io.github.daoheyan.btyport.spp

import android.util.Log
import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.protocol.StagedText
import io.github.daoheyan.btyport.state.SppStatusReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Immutable acceptance record: a send never adopts another session's capabilities/outbox. */
internal data class SppTextRequest(
    val generation: Long,
    val sessionOutbox: SppOutbox,
    val chunks: List<ByteArray>,
    val definiteRejection: Boolean = false,
)

/** Immutable acceptance record for SPP editing key commands on the same FIFO mutex. */
internal data class SppKeyActionRequest(
    val generation: Long,
    val sessionOutbox: SppOutbox,
    val action: Byte,
    val count: Int,
    val definiteRejection: Boolean = false,
)

/** Outcome of a sequenced SPP text or edit-key command. */
enum class SppDeliveryResult {
    DELIVERED,
    REJECTED_BEFORE_INJECTION,
    UNSUPPORTED_ENCODING,
    FAILED,
}

/** Only an opted-in, matching ID receipt with status 1 may assert no injection occurred. */
internal class SppTextRejectedBeforeInjection : Exception("Peer rejected content before injection")

/**
 * Whole-command sequencing, deadlines and receipts. One instance belongs to the controller,
 * rather than a socket/Service, so the text mutex continues to serialize across replacement.
 * SessionAccess performs brief atomic checks; receipt waits never hold the connection lock.
 */
internal class SppTextSender(private val sessions: SessionAccess) {
    interface SessionAccess {
        fun beginText(request: SppTextRequest): Boolean
        fun finishText(request: SppTextRequest)
        fun fail(request: SppTextRequest, reason: SppStatusReason)
        fun beginKeyAction(request: SppKeyActionRequest): Boolean = false
        fun finishKeyAction(request: SppKeyActionRequest) = Unit
        fun failKeyAction(request: SppKeyActionRequest, reason: SppStatusReason) = Unit
    }

    private val commandMutex = Mutex()

    /** Includes mutex wait, every chunk and every receipt in the original command deadline. */
    suspend fun send(request: SppTextRequest, deadlineMs: Long): SppDeliveryResult = executeCommand(
        label = "TEXT",
        timeoutMs = if (request.chunks.size > 1) {
            SppTextDeadlines.stagedMs(request.chunks.sumOf { it.size })
        } else {
            deadlineMs
        },
        outbox = request.sessionOutbox,
        definiteRejection = request.definiteRejection,
        begin = { sessions.beginText(request) },
        enqueue = { id ->
            request.sessionOutbox.sendStaged(id, StagedText.frames(id, request.chunks), request.definiteRejection)
        },
        finish = { sessions.finishText(request) },
        fail = { reason -> sessions.fail(request, reason) },
    )

    /** Serializes edit keys with text on [commandMutex] so delivery and failure order never cross. */
    suspend fun sendKeyAction(request: SppKeyActionRequest, deadlineMs: Long = SppTextDeadlines.SHORT_COMMAND_MS): SppDeliveryResult =
        executeCommand(
            label = "KEY_ACTION",
            timeoutMs = deadlineMs,
            outbox = request.sessionOutbox,
            definiteRejection = request.definiteRejection,
            begin = { sessions.beginKeyAction(request) },
            enqueue = { id ->
                val payload = SppProtocol.keyActionPayload(id, request.action, request.count)
                request.sessionOutbox.sendKeyAction(id, SppFrame(SppFrameType.KEY_ACTION, payload), request.definiteRejection)
            },
            finish = { sessions.finishKeyAction(request) },
            fail = { reason -> sessions.failKeyAction(request, reason) },
        )

    private suspend fun executeCommand(
        label: String,
        timeoutMs: Long,
        outbox: SppOutbox,
        definiteRejection: Boolean,
        begin: () -> Boolean,
        enqueue: (Int) -> CompletableDeferred<Boolean>,
        finish: () -> Unit,
        fail: (SppStatusReason) -> Unit,
    ): SppDeliveryResult {
        val callerContext = currentCoroutineContext()
        // ID receipts do not turn short commands into a 90-second operation.
        return withTimeoutOrNull(timeoutMs) {
            commandMutex.withLock {
                if (!begin()) return@withLock SppDeliveryResult.FAILED
                var receipt: CompletableDeferred<Boolean>? = null
                var confirmed = false
                var uncertain = true
                var failureReason = SppStatusReason.STAGED_UNCONFIRMED
                try {
                    val id = StagedText.id()
                    receipt = enqueue(id)
                    confirmed = receipt.await()
                    if (!confirmed) Log.w(TAG, "$label 未獲確認，結果可能不明，停止後續輸入")
                    if (confirmed) SppDeliveryResult.DELIVERED else SppDeliveryResult.FAILED
                } catch (e: SppTextRejectedBeforeInjection) {
                    if (!definiteRejection) throw e
                    uncertain = false
                    Log.w(TAG, "$label 在注入前被明確拒絕；停止該輸入 context，保留傳輸連線")
                    SppDeliveryResult.REJECTED_BEFORE_INJECTION
                } catch (e: CancellationException) {
                    failureReason = if (e is TimeoutCancellationException && callerContext.isActive) {
                        SppStatusReason.STAGED_UNCONFIRMED
                    } else SppStatusReason.STAGED_CANCELLED
                    throw e
                } finally {
                    receipt?.let { if (!it.isCompleted) outbox.cancelText(it) }
                    finish()
                    // Retire the accepted owner before unlocking; replacement generations are untouched.
                    if (!confirmed && uncertain) fail(failureReason)
                }
            }
        } ?: SppDeliveryResult.FAILED
    }

    private companion object { const val TAG = "SppTextSender" }
}
