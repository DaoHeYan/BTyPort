package io.github.daoheyan.btyport

/**
 * Process-wide pure-logic state machine unifying connection runtime lifecycle
 * (STOPPED / RUNNING [initializing -> initialized] / CLOSING),
 * platform cleanup mutual exclusion / deferred waiters, and pending connection intent.
 */
internal class ProcessLifecycleStateMachine {
    enum class FinishAction { RESTART, STOP, STALE }

    sealed class ShutdownDecision {
        data object Ignored : ShutdownDecision()
        data class StoppedBeforeInit(val generation: Long) : ShutdownDecision()
        data class Closing(val closingGeneration: Long, val cleanupToken: Long) : ShutdownDecision()
    }

    data class Pending(
        val target: String? = null,
        val touchpadMode: Boolean? = null,
        val disableAutoPair: Boolean = false,
    )

    private enum class State { RUNNING, CLOSING, STOPPED }

    private data class Snapshot(
        val state: State = State.STOPPED,
        val initialized: Boolean = false,
        val generation: Long = 0L,
    )

    private val lock = Any()
    private var state = State.STOPPED
    private var initialized = false
    private var generation = 0L
    private var restartRequested = false
    @Volatile private var snapshot = Snapshot()

    private var cleanupGeneration = 0L
    private val closingTokens = mutableSetOf<Long>()
    private val waiters = mutableMapOf<Any, () -> Unit>()

    private var pending = Pending()

    private fun publishSnapshot() {
        snapshot = Snapshot(state, initialized, generation)
    }

    /** Lock-free read: callers (e.g. input threads holding HID locks) never wait on initialization. */
    fun isAcceptingCommands(): Boolean = snapshot.state == State.RUNNING

    /** Lock-free read: true while orderly shutdown cleanup is still unwinding. */
    fun isClosing(): Boolean = snapshot.state == State.CLOSING

    /** Lock-free read: true once transport initialization for the current RUNNING generation finished. */
    fun isRunning(): Boolean = snapshot.let { it.state == State.RUNNING && it.initialized }

    fun runningGeneration(): Long? = snapshot.let {
        it.generation.takeIf { _ -> it.state == State.RUNNING }
    }

    fun readyGeneration(): Long? = snapshot.let {
        it.generation.takeIf { _ -> it.state == State.RUNNING && it.initialized }
    }

    /** True means this call owns a new RUNNING transition and must initialize Bluetooth. */
    fun requestRunning(): Boolean = synchronized(lock) {
        when (state) {
            State.RUNNING -> false
            State.CLOSING -> {
                restartRequested = true
                false
            }
            State.STOPPED -> {
                state = State.RUNNING
                initialized = false
                generation++
                publishSnapshot()
                true
            }
        }
    }

    fun markInitialized(expectedGeneration: Long? = null): Boolean = synchronized(lock) {
        if (state != State.RUNNING) return false
        if (expectedGeneration != null && generation != expectedGeneration) return false
        initialized = true
        publishSnapshot()
        true
    }

    fun beginShutdown(waiterKey: Any? = null): ShutdownDecision = synchronized(lock) {
        if (state != State.RUNNING) return ShutdownDecision.Ignored
        waiterKey?.let { waiters.remove(it) }
        if (!initialized) {
            state = State.STOPPED
            restartRequested = false
            pending = Pending()
            generation++
            publishSnapshot()
            ShutdownDecision.StoppedBeforeInit(generation)
        } else {
            state = State.CLOSING
            initialized = false
            restartRequested = false
            val closingGen = ++generation
            publishSnapshot()
            val token = (++cleanupGeneration).also { closingTokens += it }
            ShutdownDecision.Closing(closingGen, token)
        }
    }

    /** Clears deferred restart intent when an un-revived Service is externally destroyed while CLOSING. */
    fun cancelRestartIfClosing() = synchronized(lock) {
        if (state == State.CLOSING) {
            restartRequested = false
        }
    }

    fun finishShutdown(closingGeneration: Long, cleanupToken: Long? = null): FinishAction {
        val (action, resumes) = synchronized(lock) {
            val released = cleanupToken != null && closingTokens.remove(cleanupToken) && closingTokens.isEmpty()
            val pendingResumes = if (released) waiters.values.toList().also { waiters.clear() } else emptyList()
            val result = if (state != State.CLOSING || generation != closingGeneration) {
                FinishAction.STALE
            } else if (restartRequested) {
                state = State.RUNNING
                initialized = false
                restartRequested = false
                generation++
                publishSnapshot()
                FinishAction.RESTART
            } else {
                state = State.STOPPED
                publishSnapshot()
                FinishAction.STOP
            }
            result to pendingResumes
        }
        resumes.forEach { it() }
        return action
    }

    fun isStoppedAt(targetGeneration: Long): Boolean = snapshot.let {
        it.state == State.STOPPED && it.generation == targetGeneration
    }

    fun beginCleanup(): Long = synchronized(lock) {
        (++cleanupGeneration).also { closingTokens += it }
    }

    /** Admission and initialization share the cleanup lock; resume callbacks re-enter on main. */
    fun runOrDefer(owner: Any, resume: () -> Unit, initialize: () -> Unit): Boolean = synchronized(lock) {
        if (closingTokens.isEmpty()) {
            initialize()
            true
        } else {
            waiters[owner] = resume
            false
        }
    }

    fun finishCleanup(token: Long) {
        val resumes = synchronized(lock) {
            if (!closingTokens.remove(token) || closingTokens.isNotEmpty()) return
            waiters.values.toList().also { waiters.clear() }
        }
        resumes.forEach { it() }
    }

    fun deferConnect(target: String) = synchronized(lock) {
        pending = pending.copy(target = target, disableAutoPair = false)
    }

    fun deferDisconnect(disableAutoPair: Boolean, nextTargetAddress: String?) = synchronized(lock) {
        pending = pending.copy(target = nextTargetAddress, disableAutoPair = disableAutoPair)
    }

    fun deferTouchpadMode(ptp: Boolean, currentMode: Boolean): Boolean = synchronized(lock) {
        val previous = pending.touchpadMode ?: currentMode
        pending = pending.copy(touchpadMode = ptp)
        previous != ptp
    }

    fun takePending(): Pending = synchronized(lock) {
        pending.also { pending = Pending() }
    }
}
