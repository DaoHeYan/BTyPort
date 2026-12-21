package io.github.daoheyan.btyport.hid

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import io.github.daoheyan.btyport.DescriptorCollection
import io.github.daoheyan.btyport.reports.PtpContact

/**
 * 把觸控板區的多指 MotionEvent 直接轉成 Precision Touchpad 報告（[TouchpadSink]）——
 * **不做任何手勢分類**，把每根手指的絕對座標、tip 狀態原樣送給 host，pinch/捲動/多指手勢
 * 全交給 Linux libinput 原生處理。這是「PTP 模式取代滑鼠」時觸控板區用的 listener。
 *
 * 座標：view 像素 → 描述符邏輯範圍（0..PTP_LOGICAL_MAX_X / Y）。contact id 用 MotionEvent
 * 的 pointerId（整段手勢穩定）。描述符目前只宣告 [DescriptorCollection.PTP_CONTACT_COUNT]
 * 指，多的忽略。
 */
class PtpTouchHandler(
    private val sink: TouchpadSink,
    private val isConnected: () -> Boolean,
) : View.OnTouchListener {
    private var gestureSink: TouchpadSink? = null

    fun reset() {
        gestureSink?.releaseSession()
        gestureSink = null
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (!isConnected()) { reset(); return true }
        val w = v.width
        val h = v.height
        if (w <= 0 || h <= 0) return true

        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            reset()
            gestureSink = sink.captureSession()
        }
        val accepted = gestureSink ?: return true
        if (!accepted.isCurrent()) { reset(); return true }
        // 這一拍正在抬起的手指 index（POINTER_UP / UP）→ 該 contact tip=false。
        val liftingIndex = when (action) {
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> event.actionIndex
            else -> -1
        }
        val cancel = action == MotionEvent.ACTION_CANCEL

        val n = minOf(event.pointerCount, DescriptorCollection.PTP_CONTACT_COUNT)
        val contacts = ArrayList<PtpContact>(n)
        for (i in 0 until n) {
            val x = (event.getX(i) / w * DescriptorCollection.PTP_LOGICAL_MAX_X).toInt()
            val y = (event.getY(i) / h * DescriptorCollection.PTP_LOGICAL_MAX_Y).toInt()
            val tip = !cancel && i != liftingIndex
            contacts += PtpContact(event.getPointerId(i), x, y, tip)
        }
        accepted.frame(contacts, button = false)

        // 全部抬起 → 再補一幀空的（contact count 0），讓 host 確實結束所有 contact。
        if (action == MotionEvent.ACTION_UP || cancel) {
            accepted.frame(emptyList(), button = false)
            gestureSink = null
        }
        return true
    }
}
