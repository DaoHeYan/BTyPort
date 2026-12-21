package io.github.daoheyan.btyport.input

/** A failed IME command closes its connection until the keyboard is explicitly reopened. */
internal class InputSessionGate {
    private var generation = 0L
    private var deliveryFloor = 0L
    private var navigationEpoch = 0L
    private var awaitingReopen = false

    @Synchronized fun capture(): Long = generation

    /** Navigation/resync rejects late callbacks from the previous InputConnection. */
    @Synchronized fun invalidate() {
        deliveryFloor = ++generation
        navigationEpoch++
    }

    /** Reset only if [session] is still current, keeping [awaitingReopen] unchanged (e.g. status 1). */
    @Synchronized fun resetIfCurrent(session: Long): Long? {
        if (!canDeliver(session)) return null
        deliveryFloor = ++generation
        navigationEpoch++
        return generation
    }

    /** Retire the editor, preserving commands already accepted before ordered navigation. */
    @Synchronized fun advanceForNavigation() { generation++ }

    @Synchronized fun isCurrent(session: Long): Boolean =
        !awaitingReopen && session == generation

    @Synchronized fun canDeliver(session: Long): Boolean =
        !awaitingReopen && session in deliveryFloor..generation

    /**
     * Capture acceptance for non-IME navigation/touchpad gestures: invalidated if an active
     * predecessor fails before execution, but never permanently locked out by [awaitingReopen]
     * so touchpad and hardware keys remain usable while the IME awaits reopen.
     */
    @Synchronized fun captureNavigationPermit(): () -> Boolean {
        val epoch = navigationEpoch
        return { synchronized(this) { epoch == navigationEpoch } }
    }

    @Synchronized fun fail(session: Long): Long? {
        if (!canDeliver(session)) return null
        awaitingReopen = true
        deliveryFloor = ++generation
        navigationEpoch++
        return generation
    }

    @Synchronized fun isAwaitingReopen(): Boolean = awaitingReopen

    @Synchronized fun isAwaitingReopen(failedGeneration: Long): Boolean =
        awaitingReopen && generation == failedGeneration

    @Synchronized fun reopen() {
        if (awaitingReopen) {
            awaitingReopen = false
            deliveryFloor = ++generation
        }
    }
}
