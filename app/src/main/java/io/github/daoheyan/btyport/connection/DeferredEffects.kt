package io.github.daoheyan.btyport.connection

/**
 * Runs external side effects (listener callbacks, SharedPreferences writes, SPP commands) only
 * after the current thread has left every guarded HID lock section.
 *
 * HID state transitions are decided while a [SessionOwner] or registration lock is held. Calling
 * a listener at that point would let arbitrary code (ConnectionManager → SppController →
 * DeviceHistoryRepository) run under the lock, which is the classic seed of a lock-order deadlock.
 * Guarded sections therefore [emit] effects; they are queued per thread and delivered in emission
 * order when the outermost guarded section exits. Outside any guarded section [emit] delivers
 * immediately, preserving the previous synchronous behaviour.
 *
 * Every effect is delivered even if an earlier one throws; the first failure is rethrown after the
 * queue drains, so a cancelled subscriber cannot suppress the notifications queued behind it.
 * Effects emitted while effects are being delivered are appended and delivered by the same drain,
 * never re-entrantly.
 */
internal class DeferredEffects {
    private class ThreadState {
        var depth = 0
        var draining = false
        val queue = ArrayDeque<() -> Unit>()
    }

    private val state = ThreadLocal.withInitial { ThreadState() }

    /** Wraps a lock section: callers must take their lock inside [block], so delivery follows release. */
    fun <T> guarded(block: () -> T): T {
        val current = state.get()
        current.depth++
        var failure: Throwable? = null
        try {
            return block()
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            current.depth--
            if (current.depth == 0) drain(current, failure)
        }
    }

    fun emit(effect: () -> Unit) {
        val current = state.get()
        current.queue.addLast(effect)
        if (current.depth == 0) drain(current, pending = null)
    }

    /** True while the current thread is inside a guarded section (used by tests and assertions). */
    val isDeferring: Boolean get() = state.get().depth > 0

    private fun drain(current: ThreadState, pending: Throwable?) {
        if (current.draining) return
        current.draining = true
        var first: Throwable? = null
        try {
            while (true) {
                val effect = current.queue.removeFirstOrNull() ?: break
                try {
                    effect()
                } catch (t: Throwable) {
                    if (first == null) first = t else first.addSuppressed(t)
                }
            }
        } finally {
            current.draining = false
        }
        val failure = first ?: return
        // A guarded block that already failed keeps its own exception; ours is attached to it.
        if (pending != null) pending.addSuppressed(failure) else throw failure
    }
}
