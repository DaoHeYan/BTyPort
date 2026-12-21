package io.github.daoheyan.btyport.spp

import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.OutputStream
import java.util.ArrayDeque

/** One FIFO per socket: relative deltas and button transitions must never overtake each other. */
internal class SppOutbox(
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxWireBytes: Long = MAX_WIRE_BYTES,
    private val onOutboundProgress: () -> Unit = {},
    private val onOverflow: () -> Unit = {},
) {
    companion object {
        const val MAX_ENTRIES = 256
        const val MAX_WIRE_BYTES = 512L * 1024
    }
    init { require(maxEntries > 0 && maxWireBytes > 0) }
    private enum class EntryState { QUEUED, WRITING, SENT }
    private enum class ReceiptKind { TEXT, KEY_ACTION }
    private data class ReceiptKey(val kind: ReceiptKind, val id: Int)
    private class Entry(
        var frames: List<SppFrame>,
        val receipt: CompletableDeferred<Boolean>? = null,
        val receiptKey: ReceiptKey? = null,
        val definiteRejection: Boolean = false,
        var state: EntryState = EntryState.QUEUED,
        var abortRequested: Boolean = false,
    ) {
        val wireBytes = frames.sumOf { it.payload.size.toLong() + 5 }
        var reserved = false
    }
    // Own the pending FIFO so cancellation can remove an entry immediately.
    // The channel carries only wakeups; conflation never drops an input entry.
    private val entries = ArrayDeque<Entry>()
    // Dedicated priority lane for PING/PONG so heartbeat is never head-of-line blocked by staged text.
    private val controlFrames = ArrayDeque<Entry>()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private val lock = Any()
    private var closed = false
    private var writing = false
    // Includes the writer's active entry; dequeuing must not free its budget.
    private var pendingEntries = 0
    private var pendingWireBytes = 0L
    private var overflowPending = false
    private val receipts = mutableSetOf<CompletableDeferred<Boolean>>()
    private val receiptEntries = mutableMapOf<CompletableDeferred<Boolean>, Entry>()
    private val keyedResults = mutableMapOf<ReceiptKey, CompletableDeferred<Boolean>>()

    // Never acquire the controller's connectLock while holding this lock.
    private inline fun <T> change(block: () -> T): T {
        var notify = false
        val result = synchronized(lock) {
            val value = block()
            if (overflowPending) { overflowPending = false; notify = true }
            value
        }
        if (notify) onOverflow()
        return result
    }

    private fun overflowLocked(): Boolean {
        closeLocked()
        overflowPending = true
        return false
    }

    private fun releaseLocked(entry: Entry) {
        if (!entry.reserved) return
        entry.reserved = false
        pendingEntries--
        pendingWireBytes -= entry.wireBytes
    }

    private fun isControlFrame(entry: Entry): Boolean =
        entry.receipt == null &&
            entry.frames.size == 1 &&
            (entry.frames[0].type == SppFrameType.PING || entry.frames[0].type == SppFrameType.PONG)

    private fun enqueueLocked(entry: Entry): Boolean {
        if (closed) return false
        if (pendingEntries >= maxEntries || entry.wireBytes > maxWireBytes - pendingWireBytes ||
            (entry.receipt != null && receipts.size >= maxEntries)) return overflowLocked()
        entry.reserved = true
        pendingEntries++
        pendingWireBytes += entry.wireBytes
        if (isControlFrame(entry)) controlFrames.addLast(entry)
        else entries.addLast(entry)
        wakeups.trySend(Unit)
        return true
    }

    fun send(frame: SppFrame): Boolean = change {
        enqueueLocked(Entry(listOf(frame)))
    }

    fun sendStaged(id: Int, frames: List<SppFrame>, definiteRejection: Boolean = false): CompletableDeferred<Boolean> =
        sendWithReceipt(ReceiptKey(ReceiptKind.TEXT, id), frames, definiteRejection)

    fun sendKeyAction(id: Int, frame: SppFrame, definiteRejection: Boolean = false): CompletableDeferred<Boolean> =
        sendWithReceipt(ReceiptKey(ReceiptKind.KEY_ACTION, id), listOf(frame), definiteRejection)

    private fun sendWithReceipt(
        key: ReceiptKey,
        frames: List<SppFrame>,
        definiteRejection: Boolean,
    ): CompletableDeferred<Boolean> = change {
        val receipt = CompletableDeferred<Boolean>()
        val entry = Entry(frames, receipt, key, definiteRejection)
        if (keyedResults.containsKey(key) || !enqueueLocked(entry)) {
            receipt.complete(false)
        } else {
            receipts.add(receipt)
            receiptEntries[receipt] = entry
            keyedResults[key] = receipt
        }
        receipt
    }

    /** Retract queued text or edit key; an active staged command can stop before remaining frames. */
    fun cancelText(receipt: CompletableDeferred<Boolean>): Boolean = synchronized(lock) {
        val entry = receiptEntries.remove(receipt) ?: return false
        when (entry.state) {
            EntryState.QUEUED -> { entries.remove(entry); releaseLocked(entry) }
            EntryState.WRITING -> entry.abortRequested = true
            // COMMIT or KEY_ACTION may already have reached the peer: result is unknown, never retry.
            EntryState.SENT -> Unit
        }
        entry.receiptKey?.let { keyedResults.remove(it) }
        receipts.remove(receipt)
        receipt.complete(false)
        true
    }

    fun onTextResult(payload: ByteArray) = onReceiptResult(ReceiptKind.TEXT, payload)

    fun onKeyActionResult(payload: ByteArray) = onReceiptResult(ReceiptKind.KEY_ACTION, payload)

    private fun onReceiptResult(kind: ReceiptKind, payload: ByteArray) = synchronized(lock) {
        if (payload.size != 5) return@synchronized
        val id = java.nio.ByteBuffer.wrap(payload, 0, 4).int
        val receipt = keyedResults.remove(ReceiptKey(kind, id)) ?: return@synchronized
        receipts.remove(receipt)
        val entry = receiptEntries.remove(receipt)
        if (payload[4] == 1.toByte() && entry?.definiteRejection == true)
            receipt.completeExceptionally(SppTextRejectedBeforeInjection())
        else receipt.complete(payload[4] == 0.toByte())
    }

    private suspend fun drainControlFrames(output: OutputStream) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val control = synchronized(lock) {
                if (closed) return
                controlFrames.pollFirst()?.also { it.state = EntryState.WRITING }
            } ?: return
            try {
                val frame = control.frames.firstOrNull() ?: continue
                output.write(frame.toBytes())
                output.flush()
            } finally {
                synchronized(lock) {
                    control.state = EntryState.SENT
                    if (!closed) releaseLocked(control)
                    control.frames = emptyList()
                }
            }
        }
    }

    suspend fun writeTo(output: OutputStream) {
        while (true) {
            drainControlFrames(output)
            val entry = change {
                if (closed) return@change null
                entries.pollFirst()?.also {
                    it.state = EntryState.WRITING
                    writing = true
                }
            }
            if (entry == null) {
                val hasMoreControl = synchronized(lock) { !closed && controlFrames.isNotEmpty() }
                if (hasMoreControl) continue
                if (wakeups.receiveCatching().isClosed) return
                continue
            }
            try {
                for (frame in entry.frames) {
                    drainControlFrames(output)
                    currentCoroutineContext().ensureActive()
                    val continueWriting = synchronized(lock) { !closed && !entry.abortRequested }
                    if (!continueWriting) break
                    output.write(frame.toBytes())
                    output.flush()
                    if (frame.type != SppFrameType.PING && frame.type != SppFrameType.PONG) {
                        onOutboundProgress()
                    }
                }
            } finally {
                synchronized(lock) {
                    writing = false
                    entry.state = EntryState.SENT
                    if (!closed) releaseLocked(entry)
                    // SENT staged entries retain only confirmation/cancellation metadata.
                    entry.frames = emptyList()
                }
            }
        }
    }

    fun close() = synchronized(lock) { closeLocked() }

    private fun closeLocked() {
        closed = true
        entries.clear()
        controlFrames.clear()
        wakeups.cancel()
        receipts.forEach { it.complete(false) }
        receipts.clear()
        receiptEntries.clear()
        keyedResults.clear()
        pendingEntries = 0
        pendingWireBytes = 0
    }
}
