package io.github.daoheyan.btyport.hid

import android.annotation.SuppressLint
import android.util.Log
import io.github.daoheyan.btyport.reports.ConsumerReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock

/**
 * Consumer Control HID 寫入器（Report ID 3，16-bit single usage array）。
 *
 * 負責把 Vol+/Vol-/Mute/Play・Pause/Sleep/Prev/Home/Back 的「按下/放開」
 * 序列化送到目前連線中的裝置。
 *
 * @param scope 通常傳 [HidScope.scope]（process-scope）；保留目前 session 的 press/release 順序。
 *              reset 先失效舊工作，再對目前目的地送全零 report。
 * @param sink HID 報文寫入口，回傳平台接受結果。
 */
@SuppressLint("MissingPermission")
class HidConsumerSender(
    private val scope: CoroutineScope,
    private val sink: HidReportSink,
) {
    private val report = ConsumerReport()
    private val inputSession: HidInputSession = HidInputSession(sink, onOverload = { resetImmediately() })

    fun captureGesture(): (() -> Unit) -> Boolean = inputSession.captureAction()
    internal suspend fun awaitInputIdle() = inputSession.awaitIdle()

    fun press(usage: Int) {
        Log.d(TAG, "按下 0x${usage.toString(16)}")
        inputSession.launch(scope) {
            // Consumer Control (Report ID 3) must not stall behind long SPP text waits on KeyboardMutex.
            // Ordered remote actions (Power/Home/Back/PlayPause) already serialize through keyboard.launchInput.
            HidScope.ConsumerMutex.withLock {
                inputSession.write { destination ->
                    val previous = report.bytes.copyOf()
                    report.press(usage)
                    if (!destination.send(ConsumerReport.ID, report.bytes.copyOf())) {
                        previous.copyInto(report.bytes)
                        Log.w(TAG, "Consumer press rejected")
                    }
                }
            }
        }
    }

    fun release(usage: Int) {
        Log.d(TAG, "釋放 0x${usage.toString(16)}")
        inputSession.launch(scope) {
            HidScope.ConsumerMutex.withLock {
                val snapshot = inputSession.write {
                    if (report.release(usage)) report.bytes.copyOf() else null
                }
                if (snapshot == null) return@withLock
                // 保留 3 次 idempotent release（間隔 20ms）的既有相容策略。
                // 送 snapshot 而非 report.bytes：避免重送途中被 resetImmediately 改掉內容。
                var accepted = false
                repeat(RELEASE_ATTEMPTS) { attempt ->
                    val sent = inputSession.write { destination -> destination.send(ConsumerReport.ID, snapshot) }
                    accepted = accepted || sent
                    if (attempt + 1 < RELEASE_ATTEMPTS) delay(RELEASE_GAP_MS)
                }
                if (!accepted) {
                    inputSession.write { report.press(usage) }
                    Log.w(TAG, "Consumer release rejected by all attempts; retain owner for retry")
                }
            }
        }
    }

    /**
     * 立即把 report 清空並送出（best-effort，給斷線/onPause 用）。
     *
     * 刻意「不」走 HidScope.ConsumerMutex（連線可能已死，等鎖會卡住呼叫端 main thread），
     * reset 與每次 report write 共用 session lock，先失效舊工作，再送全零 report。
     */
    fun resetImmediately() = inputSession.reset {
        report.reset()
        sink.captureSession().send(ConsumerReport.ID, report.bytes.copyOf())
    }

    companion object {
        // Existing host compatibility policy; local acceptance does not prove host UP.
        private const val RELEASE_ATTEMPTS = 3
        private const val RELEASE_GAP_MS = 20L
        private const val TAG = "HidConsumer"
    }
}
