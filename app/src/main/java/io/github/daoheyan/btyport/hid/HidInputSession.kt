package io.github.daoheyan.btyport.hid

import kotlinx.coroutines.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Captures ownership before enqueue; reset and the final report write share one short lock. */
internal class HidInputSession(
    private val sink: HidReportSink,
    private val dispatcher: CoroutineDispatcher = HidScope.KeyboardDispatcher,
    private val onOverload: () -> Unit = {},
) {
    private val lock = Any()
    private var generation = 0L
    private var tail: Job? = null
    private var acceptedDestination: HidReportSink? = null
    private val pending = LinkedHashSet<Job>()
    private class Ticket(val owner: HidInputSession, val generation: Long, val sink: HidReportSink) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Ticket>
    }

    /** Classify and enqueue pointer intent atomically with reset and ticket capture. */
    fun <T> accept(action: () -> T): T = synchronized(lock) { action() }

    /** Appending to a queued command must not overtake another accepted physical input. */
    fun appendIfTail(command: Job, append: () -> Boolean): Boolean = synchronized(lock) {
        tail === command && command.isActive && append()
    }

    suspend fun awaitIdle() { synchronized(lock) { pending.toList() }.joinAll() }

    fun captureAction(): (() -> Unit) -> Boolean = synchronized(lock) {
        val acceptedGeneration = generation
        val destination = sink.captureSession()
        val dispatch = { action: () -> Unit ->
            synchronized(lock) {
                if (acceptedGeneration != generation || !destination.isCurrent()) false
                else {
                    val previous = acceptedDestination
                    acceptedDestination = destination
                    try { action(); true } finally { acceptedDestination = previous }
                }
            }
        }
        dispatch
    }

    /** Expose the captured destination used for the next launch without creating extra state. */
    fun currentDestination(): HidReportSink = synchronized(lock) { acceptedDestination ?: sink.captureSession() }

    fun launch(scope: CoroutineScope, ordered: Boolean = true, onRejected: () -> Unit = {},
               queueWaitMs: Long? = null, onQueueTimeout: () -> Unit = {}, block: suspend () -> Unit): Job {
        val job = synchronized(lock) {
            if (pending.size >= MAX_PENDING_COMMANDS) {
                // A sender must abort/release its current state, rather than drop only a queued UP.
                android.util.Log.w("HidInputSession", "Input queue full; reject and reset sender")
                onOverload()
                onRejected()
                return Job().also { it.cancel(CancellationException("HID input queue full")) }
            }
            val ticket = Ticket(this, generation, acceptedDestination ?: sink.captureSession())
            val predecessor = if (ordered) tail else null
            scope.launch(dispatcher + ticket, start = CoroutineStart.LAZY) {
                // limitedParallelism(1) only limits concurrent execution; after a suspension it
                // does not promise that independently launched coroutines resume in launch order.
                // Candidate replacement is often two commands (backspace, then replacement), so
                // make that ordering explicit.
                if (queueWaitMs == null) predecessor?.join()
                else if (withTimeoutOrNull(queueWaitMs) { predecessor?.join(); true } != true) {
                    onQueueTimeout()
                    return@launch
                }
                // A cancelled owner marks itself before reaching its children; a command woken
                // by its predecessor in that window must not run.
                scope.ensureActive()
                run(block)
            }.also { command ->
                if (ordered) tail = command
                pending += command
                command.invokeOnCompletion { synchronized(lock) { pending -= command } }
            }
        }
        job.start()
        return job
    }

    suspend fun <T> run(block: suspend () -> T): T {
        val inherited = currentCoroutineContext()[Ticket]?.takeIf { it.owner === this }
        val ticket = inherited ?: synchronized(lock) { Ticket(this, generation, sink.captureSession()) }
        return withContext(ticket) {
            write { } // Reject work that was queued before a reset.
            block()
        }
    }

    suspend fun <T> write(action: (HidReportSink) -> T): T {
        val context = currentCoroutineContext()
        val ticket = context[Ticket]
        return synchronized(lock) {
            context.ensureActive()
            if (ticket?.owner !== this || ticket.generation != generation || !ticket.sink.isCurrent()) {
                throw CancellationException("Input belongs to an old connection")
            }
            action(ticket.sink)
        }
    }

    fun reset(release: () -> Unit) = synchronized(lock) {
        generation++
        tail = null
        pending.toList().forEach { it.cancel(CancellationException("Input reset")) }
        // Cancellation is not completion: cleanup may still hold resources. Keep counting
        // cancelled commands until their completion callback returns capacity.
        release()
    }

    companion object {
        // Bound accepted coroutine work (including the running command), independently of SPP outbox.
        internal const val MAX_PENDING_COMMANDS = 64
    }
}
