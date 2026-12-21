package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.hid.MouseSink

/** Pure movement stays responsive; a press owns ordered DOWN/MOVE/UP through the text FIFO. */
internal class OrderedMouseSink(
    private val delegate: MouseSink,
    private val onNavigation: () -> Unit,
    private val enqueue: (release: Boolean, onRejected: () -> Unit, command: suspend () -> Unit) -> Unit,
    private val hasPendingNavigation: () -> Boolean = { false },
    private val isAccepted: () -> Boolean = { true },
) : MouseSink {
    internal constructor(
        delegate: MouseSink,
        onNavigation: () -> Unit,
        enqueue: (release: Boolean, command: suspend () -> Unit) -> Unit,
        hasPendingNavigation: () -> Boolean = { false },
        isAccepted: () -> Boolean = { true },
    ) : this(
        delegate = delegate,
        onNavigation = onNavigation,
        enqueue = { release, _, command -> enqueue(release, command) },
        hasPendingNavigation = hasPendingNavigation,
        isAccepted = isAccepted,
    )

    private var ordered = false
    private var heldLeft = false
    private var heldRight = false
    private val held: Boolean get() = heldLeft || heldRight
    private val coalesceLock = Any()
    private var pendingMotion: PendingMotion? = null
    // Incremented when a release command is rejected by a full queue so earlier queued
    // DOWN/MOVE/click lambdas on this gesture cannot run after the fallback release.
    private val releaseEpoch = java.util.concurrent.atomic.AtomicLong(0L)

    private class PendingMotion(
        val left: Boolean,
        val right: Boolean,
        var dx: Long = 0,
        var dy: Long = 0,
        var wheel: Long = 0,
        var hWheel: Long = 0,
        var fineV: Long = 0,
        var fineH: Long = 0,
        var hasUpdate: Boolean = false,
        var consumed: Boolean = false,
    )

    override fun captureSession(): MouseSink = this
    override fun isCurrent() = isAccepted() && delegate.isCurrent()
    override suspend fun awaitIdle() = delegate.awaitIdle()

    private fun sealPendingMotion() {
        synchronized(coalesceLock) { pendingMotion = null }
    }

    private fun enqueuePendingMotion(slot: PendingMotion) {
        val epoch = releaseEpoch.get()
        enqueue(false, {}) {
            val sendUpdate: Boolean
            val dx: Int
            val dy: Int
            val wheel: Int
            val hWheel: Int
            val fineV: Int
            val fineH: Int
            val left: Boolean
            val right: Boolean
            synchronized(coalesceLock) {
                slot.consumed = true
                if (pendingMotion === slot) pendingMotion = null
                sendUpdate = slot.hasUpdate
                dx = slot.dx.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                dy = slot.dy.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                wheel = slot.wheel.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                hWheel = slot.hWheel.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                fineV = slot.fineV.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                fineH = slot.fineH.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                left = slot.left
                right = slot.right
            }
            if (releaseEpoch.get() == epoch && isAccepted() && delegate.isCurrent()) {
                if (sendUpdate) delegate.update(dx, dy, left, right, wheel, hWheel)
                if (fineV != 0 || fineH != 0) delegate.scrollFine(fineV, fineH)
                delegate.awaitIdle()
            }
        }
    }

    private fun submit(release: Boolean = false, settleRelease: Boolean = release, action: () -> Unit) {
        sealPendingMotion()
        val epoch = releaseEpoch.get()
        val onRejected: () -> Unit = if (release) {
            {
                releaseEpoch.incrementAndGet()
                delegate.releaseSession()
            }
        } else {
            {}
        }
        enqueue(release, onRejected) {
            if (release) {
                if (delegate.isCurrent()) action() else delegate.releaseSession()
                delegate.awaitRelease()
            } else if (releaseEpoch.get() == epoch && isAccepted() && delegate.isCurrent()) {
                action()
                if (settleRelease) delegate.awaitRelease() else delegate.awaitIdle()
            }
        }
    }

    override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
        val pressed = left || right
        if (!isCurrent()) {
            if (held && !pressed) releaseSession()
            return
        }
        val buttonsChanged = left != heldLeft || right != heldRight
        if (pressed && !held) { onNavigation(); ordered = true }
        if (ordered || hasPendingNavigation()) {
            if (!buttonsChanged) {
                var newSlot: PendingMotion? = null
                synchronized(coalesceLock) {
                    val current = pendingMotion
                    if (current != null && !current.consumed && current.left == left && current.right == right) {
                        current.dx += dx
                        current.dy += dy
                        current.wheel += wheel
                        current.hWheel += hWheel
                        current.hasUpdate = true
                    } else {
                        newSlot = PendingMotion(
                            left = left,
                            right = right,
                            dx = dx.toLong(),
                            dy = dy.toLong(),
                            wheel = wheel.toLong(),
                            hWheel = hWheel.toLong(),
                            hasUpdate = true,
                        ).also { pendingMotion = it }
                    }
                }
                newSlot?.let(::enqueuePendingMotion)
            } else {
                submit(release = held && !pressed) { delegate.update(dx, dy, left, right, wheel, hWheel) }
            }
        } else {
            delegate.update(dx, dy, left, right, wheel, hWheel)
        }
        heldLeft = left
        heldRight = right
    }

    override fun click(left: Boolean) {
        if (!isCurrent()) return
        onNavigation()
        ordered = true
        submit(settleRelease = true) { delegate.click(left) }
    }

    override fun scrollFine(vDelta: Int, hDelta: Int) {
        if (!isCurrent() || (vDelta == 0 && hDelta == 0)) return
        if (ordered || hasPendingNavigation()) {
            var newSlot: PendingMotion? = null
            synchronized(coalesceLock) {
                val current = pendingMotion
                if (current != null && !current.consumed) {
                    current.fineV += vDelta
                    current.fineH += hDelta
                } else {
                    newSlot = PendingMotion(
                        left = heldLeft,
                        right = heldRight,
                        fineV = vDelta.toLong(),
                        fineH = hDelta.toLong(),
                    ).also { pendingMotion = it }
                }
            }
            newSlot?.let(::enqueuePendingMotion)
        } else {
            delegate.scrollFine(vDelta, hDelta)
        }
    }

    override fun releaseSession() {
        sealPendingMotion()
        if (ordered) enqueue(true, {
            releaseEpoch.incrementAndGet()
            delegate.releaseSession()
        }) {
            delegate.releaseSession()
            delegate.awaitRelease()
        }
        else delegate.releaseSession()
        heldLeft = false
        heldRight = false
    }

    override fun pinchBegin(x0: Int, y0: Int, x1: Int, y1: Int) = delegate.pinchBegin(x0, y0, x1, y1)
    override fun pinchUpdate(x0: Int, y0: Int, x1: Int, y1: Int) = delegate.pinchUpdate(x0, y0, x1, y1)
    override fun pinchEnd() = delegate.pinchEnd()
}
