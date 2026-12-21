package io.github.daoheyan.btyport.connection

/**
 * Issues opaque owners and invalidates every earlier asynchronous callback atomically.
 *
 * With [effects], every action runs inside a [DeferredEffects.guarded] section that encloses the
 * lock, so effects emitted by the action are delivered only after this lock (and every other
 * guarded lock on the thread) has been released. Owners that nest into each other pass the same
 * [lock] (see BluetoothController's lock order); the generation stays per owner.
 */
internal class SessionOwner(
    private val effects: DeferredEffects? = null,
    private val lock: Any = Any(),
) {
    private var generation = 0L

    fun next(): Long = synchronized(lock) { ++generation }
    fun current(): Long = synchronized(lock) { generation }
    fun invalidate() = synchronized(lock) { generation++ }
    fun isCurrent(owner: Long): Boolean = synchronized(lock) { generation == owner }

    /** Cancel or update current timers atomically with guarded result publication. */
    fun <T> runCurrent(action: () -> T): T = guarded { synchronized(lock) { action() } }

    /** Checking an owner and applying its result must not race with invalidation. */
    fun runIfCurrent(owner: Long, action: () -> Unit): Boolean = guarded {
        synchronized(lock) {
            if (generation != owner) return@synchronized false
            action()
            true
        }
    }

    // Not `effects?.guarded(block) ?: block()`: a null result would run the action twice.
    private fun <T> guarded(block: () -> T): T {
        val gate = effects ?: return block()
        return gate.guarded(block)
    }
}
