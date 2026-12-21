package io.github.daoheyan.btyport.hid

import android.util.Log
import io.github.daoheyan.btyport.DescriptorCollection
import io.github.daoheyan.btyport.reports.PtpContact
import io.github.daoheyan.btyport.reports.PtpReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.withLock

/**
 * Precision Touchpad HID 寫入器（Report ID 4）。把每幀觸控狀態打包成 PTP 報告送出，
 * 走 [HidScope] 單執行緒 dispatcher + Mutex 序列化（與滑鼠/鍵盤 sender 一致）。
 *
 * 單一 worker／有界 frame 佇列保留 tip/button 邊界，純移動僅保留最新待送樣本。
 * 用 withLock（非 tryLock）保持 tip-down/up 順序；每個 batch 在排隊前固定目的地。
 * reset 會使舊 contact 失效。平台拒絕送出時仍無法保證 host 的 contact 狀態。
 */
class HidTouchpadSender(
    private val scope: CoroutineScope,
    private val sink: HidReportSink,
) : TouchpadSink {

    private val report = PtpReport()
    private val inputSession: HidInputSession = HidInputSession(sink, HidScope.PointerDispatcher, onOverload = { resetImmediately() })

    private data class Frame(val contacts: List<PtpContact>, val button: Boolean) {
        fun sameState(other: Frame) = button == other.button &&
            contacts.map { it.id to it.tip } == other.contacts.map { it.id to it.tip }
    }
    private class Batch(val isCurrent: () -> Boolean) {
        val frames = ArrayDeque<Frame>()
        var job: Job? = null
    }
    private var batch: Batch? = null
    private var suppressUntilLift = false

    override fun captureSession(): TouchpadSink {
        val accepted = inputSession.accept {
            suppressUntilLift = false
            inputSession.captureAction()
        }
        return object : TouchpadSink {
            override fun captureSession() = this
            override fun isCurrent() = accepted { }
            override fun frame(contacts: List<PtpContact>, button: Boolean) {
                accepted { this@HidTouchpadSender.frame(contacts, button) }
            }
        }
    }

    override fun frame(contacts: List<PtpContact>, button: Boolean) {
        val frame = Frame(contacts.take(DescriptorCollection.PTP_CONTACT_COUNT), button)
        inputSession.accept {
            if (suppressUntilLift) {
                if (frame.contacts.none { it.tip } && !button) suppressUntilLift = false
                return@accept
            }
            if (batch?.isCurrent?.invoke() == false) {
                batch?.job?.cancel()
                batch = null
            }
            val pending = batch ?: run {
                val guard = inputSession.captureAction()
                Batch { guard { } }.also { batch = it }
            }
            val last = pending.frames.lastOrNull()
            if (last != null && last.sameState(frame)) {
                // Only replace an already queued movement sample. First DOWN and UP boundaries stay.
                // Preserve the first sample of a new state, then coalesce its subsequent samples.
                val beforeLast = pending.frames.elementAtOrNull(pending.frames.size - 2)
                if (beforeLast != null && beforeLast.sameState(last)) pending.frames.removeLast()
            }
            if (pending.frames.size >= MAX_PENDING_FRAMES) {
                Log.w(TAG, "PTP boundary queue overloaded; abort gesture until lift")
                resetImmediately()
                suppressUntilLift = frame.contacts.any { it.tip } || button
                return@accept
            }
            pending.frames.addLast(frame)
            if (pending.job == null) {
                pending.job = inputSession.launch(scope) {
                    while (true) {
                        // Acquire the pointer lock before taking a sample: producers can replace
                        // pending moves while another pointer command is holding the resource.
                        val sent = HidScope.PointerMutex.withLock {
                            inputSession.write { destination ->
                                val next = pending.frames.removeFirstOrNull()
                                if (next == null) {
                                    if (batch === pending) batch = null
                                    false
                                } else {
                                    sendFrame(destination, next)
                                    true
                                }
                            }
                        }
                        if (!sent) break
                    }
                }
                pending.job?.invokeOnCompletion {
                    inputSession.accept { if (batch === pending) batch = null }
                }
            }
        }
    }

    /** Called only inside inputSession.write, which also guards [report]. */
    private fun sendFrame(destination: HidReportSink, frame: Frame) {
        report.set(frame.contacts, frame.button)
        val snapshot = report.bytes.copyOf()
        try {
            if (!destination.send(DescriptorCollection.TOUCHPAD_ID.toInt() and 0xFF, snapshot)) {
                Log.w(TAG, "PTP frame rejected")
            }
        } catch (e: CancellationException) { throw e }
        catch (e: SecurityException) { Log.e(TAG, "PTP frame 送出失敗: ${e.message}") }
    }

    /** Invalidate queued contacts before releasing the current host on pause/disconnect. */
    fun resetImmediately() = inputSession.reset {
        batch?.job?.cancel()
        batch = null
        suppressUntilLift = false
        report.set(emptyList(), button = false)
        sink.captureSession().send(DescriptorCollection.TOUCHPAD_ID.toInt() and 0xFF, report.bytes.copyOf())
    }

    companion object {
        // Resource budget for state boundaries, not a timing/host compatibility delay.
        internal const val MAX_PENDING_FRAMES = 32
        private const val TAG = "HidTouchpadSender"
    }
}
