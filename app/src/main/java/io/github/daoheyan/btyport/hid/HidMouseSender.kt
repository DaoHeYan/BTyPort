package io.github.daoheyan.btyport.hid

import android.annotation.SuppressLint
import android.util.Log
import android.os.SystemClock
import io.github.daoheyan.btyport.reports.MouseReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * Mouse Control HID 寫入器（Report ID 2）。
 *
 * @param sink HID 報文寫入口；每筆工作在排隊前固定目的地。
 */
@SuppressLint("MissingPermission")
class HidMouseSender(
    private val scope: CoroutineScope,
    private val sink: HidReportSink,
    private val nowMs: () -> Long = { SystemClock.uptimeMillis() },
) : MouseSink {
    private val report = MouseReport()
    private val inputSession: HidInputSession = HidInputSession(sink, HidScope.PointerDispatcher, onOverload = { resetImmediately() })
    private val SEND_INTERVAL = 16L
    // Accepted update intent, including queued DOWNs. Protected by inputSession's lock.
    private var requestedLeft = false
    private var requestedRight = false
    private var lastSendTime: Long? = null
    private var fineWheelRemain = 0
    // Pending movement deltas accumulated during throttle windows or contended tryLock() calls.
    // Protected by inputSession's lock alongside requestedLeft / requestedRight / lastSendTime.
    private var pendingDx = 0L
    private var pendingDy = 0L
    private var pendingOwner: HidReportSink? = null
    private var moveFlushInFlight = false
    private var moveFlushGeneration = 0L
    private var tailFlushJob: Job? = null

    override fun captureSession(): MouseSink = CapturedMouseSink(this, dispatch = inputSession.captureAction())
    override suspend fun awaitIdle() = inputSession.awaitIdle()
    override suspend fun awaitRelease() {
        inputSession.awaitIdle()
        delay(RELEASE_SETTLE_MS)
    }

    private fun clearPendingLocked() {
        pendingDx = 0L
        pendingDy = 0L
        pendingOwner = null
        val pendingTail = tailFlushJob
        tailFlushJob = null
        pendingTail?.cancel()
    }

    private fun scheduleTailFlushLocked(owner: HidReportSink, remainingMs: Long) {
        if (!owner.isCurrent() || tailFlushJob != null || moveFlushInFlight) return
        val waitMs = remainingMs.coerceAtLeast(1L)
        val flushGen = moveFlushGeneration
        lateinit var job: Job
        job = scope.launch(HidScope.PointerDispatcher) {
            delay(waitMs)
            inputSession.accept {
                if (tailFlushJob === job) tailFlushJob = null
                if (moveFlushGeneration != flushGen) return@accept
                val currentOwner = pendingOwner ?: return@accept
                if (!currentOwner.isCurrent()) {
                    clearPendingLocked()
                    return@accept
                }
                if (pendingDx == 0L && pendingDy == 0L || moveFlushInFlight) return@accept
                launchMoveFlushLocked(currentOwner)
            }
        }
        tailFlushJob = job
        job.invokeOnCompletion {
            inputSession.accept {
                if (tailFlushJob === job) tailFlushJob = null
            }
        }
    }

    private fun launchMoveFlushLocked(owner: HidReportSink) {
        if (moveFlushInFlight || !owner.isCurrent()) return
        val pendingTail = tailFlushJob
        tailFlushJob = null
        pendingTail?.cancel()
        moveFlushInFlight = true
        val flushGen = moveFlushGeneration
        val left = requestedLeft
        val right = requestedRight
        val job = inputSession.launch(scope, ordered = false) {
            if (!HidScope.PointerMutex.tryLock()) return@launch
            try {
                // report 與 pendingDx/pendingDy/lastSendTime 皆由 session lock 保護。
                inputSession.write { destination ->
                    val sendDx = pendingDx
                    val sendDy = pendingDy
                    if (sendDx == 0L && sendDy == 0L) return@write
                    clearPendingLocked()
                    lastSendTime = nowMs()
                    sendReportChunksLocked(destination, sendDx, sendDy, 0L, left, right)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                Log.e(TAG, "sendMouseUpdate 失敗: ${e.message}")
            } finally {
                HidScope.PointerMutex.unlock()
            }
        }
        job.invokeOnCompletion {
            inputSession.accept {
                if (moveFlushGeneration == flushGen) {
                    moveFlushInFlight = false
                }
                val remOwner = pendingOwner
                if (remOwner != null && remOwner.isCurrent() && (pendingDx != 0L || pendingDy != 0L)) {
                    val prev = lastSendTime
                    val waitMs = if (prev != null) (SEND_INTERVAL - (nowMs() - prev)).coerceAtLeast(1L) else SEND_INTERVAL
                    scheduleTailFlushLocked(remOwner, waitMs)
                }
            }
        }
    }

    override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
        inputSession.accept { updateLocked(dx, dy, left, right, wheel, hWheel) }
    }

    private fun updateLocked(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
        val currentTime = nowMs()
        val isMove = dx != 0 || dy != 0
        val buttonsChanged = requestedLeft != left || requestedRight != right
        val prevLeft = requestedLeft
        val prevRight = requestedRight
        val owner = inputSession.currentDestination()
        if (pendingOwner != null && !pendingOwner!!.isCurrent()) {
            clearPendingLocked()
        }

        val previousTime = lastSendTime
        val throttled = isMove && !buttonsChanged && wheel == 0 && previousTime != null &&
            currentTime - previousTime < SEND_INTERVAL
        if (throttled) {
            if (owner.isCurrent()) {
                pendingOwner = owner
                pendingDx += dx.toLong()
                pendingDy += dy.toLong()
                if (tailFlushJob == null && !moveFlushInFlight) {
                    scheduleTailFlushLocked(owner, (SEND_INTERVAL - (currentTime - previousTime)).coerceAtLeast(1L))
                }
            }
            return
        }

        requestedLeft = left
        requestedRight = right

        // 點擊 / 放開按鈕 / 滾輪：保持順序 → withLock；
        // 連續滑動 (isMove 且無按鍵變化)：tryLock，拿不到鎖就保留累加位移留待下次送出。
        val mustDeliver = !isMove || wheel != 0 || buttonsChanged || left || right
        if (!mustDeliver) {
            if (owner.isCurrent()) {
                pendingOwner = owner
                pendingDx += dx.toLong()
                pendingDy += dy.toLong()
                if (moveFlushInFlight) return
                launchMoveFlushLocked(owner)
            }
            return
        }

        // Capture any accumulated movement atomically before launching an ordered event so a
        // subsequent transition cannot steal or double-send these deltas.
        val flushDx = pendingDx
        val flushDy = pendingDy
        clearPendingLocked()

        inputSession.launch(scope, ordered = true) {
            HidScope.PointerMutex.withLock {
                try {
                    inputSession.write { destination ->
                        if (buttonsChanged && (flushDx != 0L || flushDy != 0L)) {
                            lastSendTime = nowMs()
                            sendReportChunksLocked(destination, flushDx, flushDy, 0L, prevLeft, prevRight)
                            val moveDx = dx.toLong()
                            val moveDy = dy.toLong()
                            if (moveDx != 0L || moveDy != 0L) lastSendTime = nowMs()
                            sendReportChunksLocked(destination, moveDx, moveDy, wheel.toLong(), left, right)
                        } else {
                            val totalDx = flushDx + dx.toLong()
                            val totalDy = flushDy + dy.toLong()
                            if (totalDx != 0L || totalDy != 0L) lastSendTime = nowMs()
                            sendReportChunksLocked(destination, totalDx, totalDy, wheel.toLong(), left, right)
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: SecurityException) {
                    Log.e(TAG, "sendMouseUpdate 失敗: ${e.message}")
                }
            }
        }
    }

    private fun sendReportChunksLocked(
        destination: HidReportSink,
        dx: Long,
        dy: Long,
        wheel: Long,
        left: Boolean,
        right: Boolean,
    ) {
        var remDx = dx
        var remDy = dy
        var remWheel = wheel
        var wroteAny = false
        var lastSentWheel = 0
        report.leftButton = left
        report.rightButton = right
        while (!wroteAny || remDx != 0L || remDy != 0L || remWheel != 0L) {
            val stepDx = remDx.coerceIn(-MAX_AXIS_DELTA, MAX_AXIS_DELTA).toInt()
            val stepDy = remDy.coerceIn(-MAX_AXIS_DELTA, MAX_AXIS_DELTA).toInt()
            val stepWheel = remWheel.coerceIn(-MAX_AXIS_DELTA, MAX_AXIS_DELTA).toInt()
            report.dx = stepDx.toByte()
            report.dy = stepDy.toByte()
            report.wheel = stepWheel.toByte()
            wroteAny = true
            if (!destination.send(MouseReport.ID, report.bytes.copyOf())) {
                Log.w(TAG, "Mouse report rejected")
                break
            }
            lastSentWheel = stepWheel
            remDx -= stepDx
            remDy -= stepDy
            remWheel -= stepWheel
        }
        if (lastSentWheel != 0) {
            report.dx = 0
            report.dy = 0
            report.wheel = 0
            if (!destination.send(MouseReport.ID, report.bytes.copyOf())) {
                Log.w(TAG, "Mouse wheel reset rejected")
            }
        }
    }

    override fun scrollFine(vDelta: Int, hDelta: Int) {
        if (vDelta == 0) return
        inputSession.accept {
            fineWheelRemain += vDelta
            val notches = fineWheelRemain / 120
            fineWheelRemain -= notches * 120
            if (notches != 0) updateLocked(0, 0, requestedLeft, requestedRight, notches, 0)
        }
    }

    override fun click(left: Boolean) {
        // 按下→delay→放開全部收進「同一個 coroutine 且整段持鎖」。
        // 之前拆成兩個獨立 coroutine（press 一個、delayed release 一個），連續兩次 click()
        // 在單 worker dispatcher 上會排成 press,press,release,release＝一次長按，雙擊偵測
        // 因此送不出真正的 DOWN-UP-DOWN-UP。整段持有 PointerMutex 後，第二次 click 的
        // coroutine 會卡在 withLock 直到第一次完整跑完，兩次點擊才會正確序列化。
        inputSession.accept {
            if (pendingOwner != null && !pendingOwner!!.isCurrent()) {
                clearPendingLocked()
            }
            val flushDx = pendingDx
            val flushDy = pendingDy
            clearPendingLocked()
            inputSession.launch(scope) {
                HidScope.PointerMutex.withLock {
                    var failure: Exception? = null
                    try {
                        inputSession.write { destination ->
                            if (flushDx != 0L || flushDy != 0L) {
                                lastSendTime = nowMs()
                                sendReportChunksLocked(destination, flushDx, flushDy, 0L, false, false)
                            }
                            report.dx = 0; report.dy = 0; report.wheel = 0
                            report.leftButton = left; report.rightButton = !left
                            val pressed = report.bytes.copyOf()
                            try {
                                if (!destination.send(MouseReport.ID, pressed)) Log.w(TAG, "Mouse click press rejected")
                            } catch (e: SecurityException) { Log.e(TAG, "click press 權限失效", e) }
                        }
                        delay(CLICK_HOLD_MS)
                    } catch (e: Exception) {
                        failure = e
                        throw e
                    } finally {
                        // Keep the captured ticket: cancellation may release A, never replacement B.
                        try {
                            withContext(NonCancellable) {
                                inputSession.write { destination ->
                                    report.leftButton = false; report.rightButton = false
                                    val released = report.bytes.copyOf()
                                    try {
                                        if (!destination.send(MouseReport.ID, released)) Log.w(TAG, "Mouse click release rejected")
                                    } catch (e: SecurityException) { Log.e(TAG, "click release 權限失效", e) }
                                }
                            }
                        } catch (e: CancellationException) {
                            val original = failure
                            if (original is CancellationException) {
                                if (original !== e) original.addSuppressed(e)
                            } else {
                                if (original != null) e.addSuppressed(original)
                                throw e
                            }
                        } catch (e: Exception) {
                            val original = failure
                            if (original == null) throw e
                            if (original !== e) original.addSuppressed(e)
                        }
                    }
                }
            }
        }
    }

    // pinchBegin/Update/End 走預設 no-op：HID-only 模式不支援 pinch。
    // 真實 pinch 只有透過 SPP 連到 Helper 後才會生效（InjectTouchInput 雙指）。

    /**
     * 立即把狀態清空並送出（best-effort，給斷線/onPause 用）。
     *
     * 刻意「不」走 HidScope.PointerMutex —— 連線可能已死，等鎖會卡住呼叫端（通常是 main thread）。
     * reset 與每次 report write 共用 session lock，先失效舊工作，再送全零 report。
     */
    fun resetImmediately() = inputSession.reset {
        requestedLeft = false
        requestedRight = false
        lastSendTime = null
        fineWheelRemain = 0
        moveFlushGeneration++
        moveFlushInFlight = false
        clearPendingLocked()
        report.reset()
        sink.captureSession().send(MouseReport.ID, report.bytes.copyOf())
    }

    companion object {
        private const val MAX_AXIS_DELTA = 127L
        // Preserve the existing host click hold policy; shortening requires host event tests.
        private const val CLICK_HOLD_MS = 80L
        // Classic BT HID lacks host UP ACKs; yield briefly so queued SPP text cannot overtake UP.
        private const val RELEASE_SETTLE_MS = 40L
        private const val TAG = "HidMouseSender"
    }
}
