package io.github.daoheyan.btyport.ui

import android.annotation.SuppressLint
import android.view.View
import android.view.ViewConfiguration
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.databinding.ActivityMainBinding
import io.github.daoheyan.btyport.hid.PtpTouchHandler
import io.github.daoheyan.btyport.hid.RoutingMouseSink
import io.github.daoheyan.btyport.hid.TouchPadGestureHandler
import io.github.daoheyan.btyport.hid.TouchpadSink
import kotlinx.coroutines.CoroutineScope

object TouchPadBinder {

    @SuppressLint("ClickableViewAccessibility")
    fun bind(
        binding: ActivityMainBinding,
        routingMouse: RoutingMouseSink,
        isConnected: () -> Boolean,
        scope: CoroutineScope,
        touchpadSink: TouchpadSink,
        isPtpMode: () -> Boolean,
    ): () -> Unit {
        // 主 TouchPad：依 PTP 模式即時切換——
        //   PTP 開 → PtpTouchHandler（真實多指原樣送 PTP，手勢交給 host）
        //   PTP 關 → TouchPadGestureHandler（既有滑鼠手勢辨識）
        val touchSlop = ViewConfiguration.get(binding.touchPad.context).scaledTouchSlop.toFloat()
        val density = binding.touchPad.resources.displayMetrics.density
        val doubleTapSlop = maxOf(60f, 32f * density)
        val gestureHandler = TouchPadGestureHandler(
            mouse = routingMouse,
            isConnected = isConnected,
            scope = scope,
            config = TouchPadGestureHandler.Config(
                moveThreshold = touchSlop,
                doubleTapMaxDistPx = doubleTapSlop,
                density = density,
            ),
        )
        val ptpHandler = PtpTouchHandler(sink = touchpadSink, isConnected = isConnected)
        val resets = mutableListOf<() -> Unit>()
        fun install(view: View, gesture: TouchPadGestureHandler, ptp: PtpTouchHandler) {
            var ptpAtDown: Boolean? = null
            fun reset() { gesture.reset(); ptp.reset(); ptpAtDown = null }
            resets += ::reset
            view.setOnTouchListener { v, event ->
                val currentPtp = isPtpMode()
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    if (ptpAtDown != null && ptpAtDown != currentPtp) reset()
                    ptpAtDown = currentPtp
                } else if (ptpAtDown == null || ptpAtDown != currentPtp) {
                    reset()
                    return@setOnTouchListener true
                }
                if (currentPtp) ptp.onTouch(v, event) else gesture.onTouch(v, event)
            }
        }
        install(binding.touchPad, gestureHandler, ptpHandler)
        // TV TouchPad：同樣依 PTP 模式切換。非 PTP 分支走 routingMouse（跟主觸控板一致）：
        // 對端有 SPP touch 走 SPP、否則走 HID 滑鼠。不能直接用 hidMouse——PTP-only 描述符沒有
        // 滑鼠 ID 2；Windows 開 PTP 但選擇 SPP 指標時，不能在這個分支送 HID 滑鼠。
        // PTP 關 → 簡化版 TouchPadGestureHandler（無邊緣捲動/長按右鍵/雙擊拖曳/邊緣自動移動）。
        val tvPtpHandler = PtpTouchHandler(sink = touchpadSink, isConnected = isConnected)
        val tvGestureHandler = TouchPadGestureHandler(
            mouse = routingMouse,
            isConnected = isConnected,
            scope = scope,
            config = TouchPadGestureHandler.Config(
                enableEdgeScrolling = false,
                enableLongPressRightClick = false,
                enableDoubleTapDrag = false,
                enableEdgeAutoPan = false,
                moveThreshold = touchSlop,
                doubleTapMaxDistPx = doubleTapSlop,
                density = density,
            ),
        )
        binding.root.findViewById<View>(R.id.tvTouchPad)?.let { install(it, tvGestureHandler, tvPtpHandler) }
        return {
            resets.forEach { it() }
            routingMouse.reset()
        }
    }
}
