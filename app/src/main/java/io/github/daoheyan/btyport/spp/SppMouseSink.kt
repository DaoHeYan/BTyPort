package io.github.daoheyan.btyport.spp

import io.github.daoheyan.btyport.connection.BtServiceBinding
import io.github.daoheyan.btyport.connection.InputDestination
import io.github.daoheyan.btyport.connection.SppNeed
import io.github.daoheyan.btyport.hid.MouseSink
import io.github.daoheyan.btyport.state.SppSessionId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 把滑鼠 / 觸控板事件翻譯成 SPP TouchPacket 送給 Helper。
 *
 * Touch state 編碼（手機 → Helper）：
 * - 4: relative mouse move + vertical wheel（pressure 帶 wheel delta）
 * - 5: 左/右鍵狀態（x bit0=left, bit1=right）
 * - 6: horizontal wheel（x = delta）
 * - 7: high-resolution wheel（x = hWheelDelta, y = vWheelDelta；原始 Win32 WHEEL_DELTA 單位，120 = 1 格）
 * - 8: pinch begin（兩個 contact，各帶一指的正規化座標 0..10000）
 * - 9: pinch update（同上）
 * - 10: pinch end（單 contact）
 *
 * 移動 / 滾輪事件：首次累積後立即 flush 一包（消除起手延遲），之後以 4ms
 * 視窗 batch 後續事件；button / pinch 事件前先送完待送位移，維持事件順序。
 * 批次與手勢固定接受時的主機／SPP 代次；失效後不轉送新連線。
 *
 * UI 端先把 packet 序列化成 bytes，再透過 binding 的 ConnectionManager 命令入口
 * 交給 transport framing + channel 路由。
 */
class SppMouseSink internal constructor(
    private val scope: CoroutineScope,
    private val captureDestination: () -> SppSessionId?,
    private val sendPacket: (SppSessionId, ByteArray) -> Boolean,
    private val supportsFineScroll: (SppSessionId) -> Boolean,
) : MouseSink {
    internal constructor(
        scope: CoroutineScope,
        captureDestination: () -> SppSessionId?,
        sendPacket: (SppSessionId, ByteArray) -> Boolean,
    ) : this(scope, captureDestination, sendPacket, { true })

    constructor(serviceBinding: BtServiceBinding, scope: CoroutineScope) :
        this(scope, { InputDestination.capture(serviceBinding, SppNeed.TOUCH)?.spp },
            { destination, payload -> serviceBinding.commands?.sppSendTouch(destination, payload) == true },
            { destination -> serviceBinding.commands?.sppSupportsFineScroll(destination) == true })
    private var leftDown = false
    private var rightDown = false
    // dragActive also latches a missing owner: reconnect must not start an old held gesture.
    private var dragActive = false
    private var dragOwner: SppSessionId? = null
    private var pinchOwner: SppSessionId? = null
    private var pendingOwner: SppSessionId? = null
    // The host has one button state per connection, so this sink keeps one too. These record
    // which gesture pressed it (or began the pinch): only that gesture may release or end it.
    private var buttonHolder: Any? = null
    private var pinchHolder: Any? = null

    private var accumDx = 0L
    private var accumDy = 0L
    private var accumWheel = 0L
    private var accumHWheel = 0L
    private var accumFineVWheel = 0L
    private var accumFineHWheel = 0L
    private var legacyFineVRemainder = 0L
    private var legacyFineHRemainder = 0L
    private val lock = Any()
    private var flushJob: Job? = null

    override fun captureSession(): MouseSink = Session(synchronized(lock) { captureDestination() })

    private inner class Session(private val owner: SppSessionId?) : MouseSink {
        override fun captureSession(): MouseSink = this
        override fun isCurrent(): Boolean = owner != null && captureDestination() == owner
        override suspend fun awaitIdle() = this@SppMouseSink.awaitIdle()
        override fun releaseSession() {
            synchronized(lock) {
                if (!isCurrent()) return
                if (heldByAnotherLocked(this, owner)) flushPendingLocked()
                else updateHeldLocked(this, owner, 0, 0, left = false, right = false, wheel = 0, hWheel = 0)
                if (pinchHolder === this && pinchOwner == owner) pinchEndLocked()
            }
        }
        override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
            synchronized(lock) {
                if (!isCurrent()) return
                updateHeldLocked(this, owner, dx, dy, left, right, wheel, hWheel)
            }
        }
        override fun scrollFine(vDelta: Int, hDelta: Int) {
            synchronized(lock) {
                if (!isCurrent()) return
                scrollFineLocked(owner, vDelta, hDelta)
            }
        }
        override fun click(left: Boolean) {
            synchronized(lock) {
                // A click presses and releases the shared button: it would end another gesture's drag.
                if (!isCurrent() || heldByAnotherLocked(this, owner)) return
                clickLocked(owner, left)
            }
        }
        override fun pinchBegin(x0: Int, y0: Int, x1: Int, y1: Int) {
            synchronized(lock) {
                if (!isCurrent()) return
                pinchBeginLocked(owner, x0, y0, x1, y1)
                pinchHolder = this
            }
        }
        override fun pinchUpdate(x0: Int, y0: Int, x1: Int, y1: Int) {
            synchronized(lock) {
                if (!isCurrent() || pinchHolder !== this || pinchOwner != owner) return
                pinchUpdateLocked(x0, y0, x1, y1)
            }
        }
        override fun pinchEnd() {
            synchronized(lock) {
                if (!isCurrent() || pinchHolder !== this || pinchOwner != owner) return
                pinchEndLocked()
            }
        }
    }

    /** True while a different gesture holds a button on this same connection. A holder left
     *  behind by a replaced connection does not count: [updateLocked] clears that state. */
    private fun heldByAnotherLocked(holder: Any, owner: SppSessionId?): Boolean =
        dragActive && buttonHolder != null && buttonHolder !== holder && dragOwner == owner

    private fun updateHeldLocked(holder: Any, owner: SppSessionId?, dx: Int, dy: Int,
                                 left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
        if (heldByAnotherLocked(holder, owner)) {
            // Movement and scroll still flow, under the button state the holding gesture set.
            updateLocked(owner, dx, dy, leftDown, rightDown, wheel, hWheel)
            return
        }
        updateLocked(owner, dx, dy, left, right, wheel, hWheel)
        buttonHolder = if (left || right) holder else null
    }

    private companion object {
        const val FLUSH_MS = 4L
        const val LEGACY_WHEEL_DELTA = 120L
    }

    override suspend fun awaitIdle() { synchronized(lock) { flushPendingLocked() } }

    /** Best-effort immediate release for Activity pause/disconnect without waiting for flush window. */
    fun resetImmediately() {
        synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
            accumDx = 0; accumDy = 0; accumWheel = 0; accumHWheel = 0
            accumFineVWheel = 0; accumFineHWheel = 0
            legacyFineVRemainder = 0; legacyFineHRemainder = 0
            pendingOwner = null
            val hadButtons = leftDown || rightDown
            val releaseOwner = dragOwner
            leftDown = false
            rightDown = false
            dragActive = false
            dragOwner = null
            buttonHolder = null
            if (hadButtons) sendButtons(releaseOwner)
            if (pinchOwner != null) {
                pinchEndLocked()
            } else {
                pinchHolder = null
            }
        }
    }

    override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
        synchronized(lock) {
            val owner = if (dragActive) dragOwner else captureDestination()
            updateLocked(owner, dx, dy, left, right, wheel, hWheel)
            buttonHolder = if (left || right) this else null
        }
    }

    private fun updateLocked(owner: SppSessionId?, dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
        if (dragActive && dragOwner != owner) {
            leftDown = false
            rightDown = false
            dragActive = false
            dragOwner = null
        }
        if (!dragActive && (left || right)) dragOwner = owner
        if (left != leftDown || right != rightDown) {
            flushPendingLocked() // Finish movement under the previous button state first.
            leftDown = left
            rightDown = right
            sendButtons(owner)
        }
        dragActive = left || right
        if (!dragActive) dragOwner = null
        if (pendingOwner != owner) {
            flushPendingLocked()
            legacyFineVRemainder = 0; legacyFineHRemainder = 0
            pendingOwner = owner
        }
        if (owner != null) {
            accumDx += dx
            accumDy += dy
            accumWheel += wheel
            accumHWheel += hWheel
        }
        ensureFlushLoopLocked()
    }

    override fun scrollFine(vDelta: Int, hDelta: Int) {
        synchronized(lock) {
            val owner = if (dragActive) dragOwner else captureDestination()
            scrollFineLocked(owner, vDelta, hDelta)
        }
    }

    private fun scrollFineLocked(owner: SppSessionId?, vDelta: Int, hDelta: Int) {
        if (vDelta == 0 && hDelta == 0) return
        if (pendingOwner != owner) {
            flushPendingLocked()
            legacyFineVRemainder = 0; legacyFineHRemainder = 0
            pendingOwner = owner
        }
        if (owner != null) {
            if (supportsFineScroll(owner)) {
                accumFineVWheel += vDelta
                accumFineHWheel += hDelta
            } else {
                legacyFineVRemainder += vDelta
                legacyFineHRemainder += hDelta
                val notchesV = legacyFineVRemainder / LEGACY_WHEEL_DELTA
                val notchesH = legacyFineHRemainder / LEGACY_WHEEL_DELTA
                legacyFineVRemainder -= notchesV * LEGACY_WHEEL_DELTA
                legacyFineHRemainder -= notchesH * LEGACY_WHEEL_DELTA
                accumWheel += notchesV
                accumHWheel += notchesH
            }
        }
        if (hasPending()) ensureFlushLoopLocked()
    }

    private fun ensureFlushLoopLocked() {
        if (flushJob?.isActive != true) {
            flushPendingLocked()
            // Assign before starting: an immediate dispatcher must not leave a completed job behind.
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val currentJob = currentCoroutineContext()[Job]
                try {
                    while (true) {
                        delay(FLUSH_MS)
                        synchronized(lock) {
                            if (!hasPending()) {
                                if (flushJob === currentJob) flushJob = null
                                return@launch
                            }
                            flushPendingLocked()
                        }
                    }
                } finally {
                    synchronized(lock) {
                        if (flushJob === currentJob) flushJob = null
                    }
                }
            }
            flushJob = job
            job.start()
        }
    }

    private fun hasPending() =
        accumDx != 0L || accumDy != 0L || accumWheel != 0L || accumHWheel != 0L ||
            accumFineVWheel != 0L || accumFineHWheel != 0L

    // Called under lock, including before button/pinch transitions. Subtract encoded deltas so
    // a large accumulated movement or scroll is split into packets instead of clipped and lost.
    private fun flushPendingLocked() {
        while (hasPending()) {
            val dx = accumDx.coerceIn(-32768L, 32767L).toInt()
            val dy = accumDy.coerceIn(-32768L, 32767L).toInt()
            val wheel = accumWheel.coerceIn(-128L, 127L).toInt()
            val hWheel = accumHWheel.coerceIn(-32768L, 32767L).toInt()
            val fineV = accumFineVWheel.coerceIn(-32768L, 32767L).toInt()
            val fineH = accumFineHWheel.coerceIn(-32768L, 32767L).toInt()
            val packet = TouchPacket().apply {
                timestamp = System.currentTimeMillis().toInt()
                if (dx != 0 || dy != 0 || wheel != 0) {
                    contacts.add(TouchPacket.Contact(0, 4, dx.toShort(), dy.toShort(), wheel.toByte()))
                }
                if (hWheel != 0) {
                    contacts.add(TouchPacket.Contact(0, 6, hWheel.toShort(), 0, 0))
                }
                if (fineV != 0 || fineH != 0) {
                    contacts.add(TouchPacket.Contact(0, 7, fineH.toShort(), fineV.toShort(), 0))
                }
            }
            if (!send(pendingOwner, packet)) {
                accumDx = 0; accumDy = 0; accumWheel = 0; accumHWheel = 0
                accumFineVWheel = 0; accumFineHWheel = 0
                legacyFineVRemainder = 0; legacyFineHRemainder = 0
                return
            }
            accumDx -= dx
            accumDy -= dy
            accumWheel -= wheel
            accumHWheel -= hWheel
            accumFineVWheel -= fineV
            accumFineHWheel -= fineH
        }
    }

    override fun click(left: Boolean) {
        synchronized(lock) {
            val owner = if (dragActive) dragOwner else captureDestination()
            clickLocked(owner, left)
        }
    }

    private fun clickLocked(owner: SppSessionId?, left: Boolean) {
        flushPendingLocked()
        if (left) { leftDown = true; sendButtons(owner); leftDown = false; sendButtons(owner) }
        else      { rightDown = true; sendButtons(owner); rightDown = false; sendButtons(owner) }
    }

    override fun pinchBegin(x0: Int, y0: Int, x1: Int, y1: Int) {
        synchronized(lock) { pinchBeginLocked(captureDestination(), x0, y0, x1, y1) }
    }

    private fun pinchBeginLocked(owner: SppSessionId?, x0: Int, y0: Int, x1: Int, y1: Int) {
        flushPendingLocked()
        pinchOwner = owner
        pinchHolder = this
        sendPinch(8, x0, y0, x1, y1)
    }

    override fun pinchUpdate(x0: Int, y0: Int, x1: Int, y1: Int) {
        synchronized(lock) { pinchUpdateLocked(x0, y0, x1, y1) }
    }

    private fun pinchUpdateLocked(x0: Int, y0: Int, x1: Int, y1: Int) {
        flushPendingLocked()
        sendPinch(9, x0, y0, x1, y1)
    }

    override fun pinchEnd() {
        synchronized(lock) { pinchEndLocked() }
    }

    private fun pinchEndLocked() {
        flushPendingLocked()
        val packet = TouchPacket().apply {
            timestamp = System.currentTimeMillis().toInt()
            contactCount = 1
            contacts.add(TouchPacket.Contact(id = 0, state = 10, x = 0, y = 0, pressure = 0))
        }
        send(pinchOwner, packet)
        pinchOwner = null
        pinchHolder = null
    }

    private fun sendPinch(state: Int, x0: Int, y0: Int, x1: Int, y1: Int) {
        val packet = TouchPacket().apply {
            timestamp = System.currentTimeMillis().toInt()
            contactCount = 2
            contacts.add(TouchPacket.Contact(
                id = 0, state = state.toByte(),
                x = x0.coerceIn(0, 10000).toShort(), y = y0.coerceIn(0, 10000).toShort(),
                pressure = 0,
            ))
            contacts.add(TouchPacket.Contact(
                id = 1, state = state.toByte(),
                x = x1.coerceIn(0, 10000).toShort(), y = y1.coerceIn(0, 10000).toShort(),
                pressure = 0,
            ))
        }
        send(pinchOwner, packet)
    }

    private fun sendButtons(owner: SppSessionId?) {
        val flags = (if (leftDown) 1 else 0) or (if (rightDown) 2 else 0)
        val packet = TouchPacket().apply {
            timestamp = System.currentTimeMillis().toInt()
            contactCount = 1
            contacts.add(TouchPacket.Contact(
                id = 0, state = 5,
                x = flags.toShort(), y = 0, pressure = 0,
            ))
        }
        send(owner, packet)
    }

    private fun send(owner: SppSessionId?, packet: TouchPacket): Boolean =
        owner != null && sendPacket(owner, packet.toByteArray())
}
