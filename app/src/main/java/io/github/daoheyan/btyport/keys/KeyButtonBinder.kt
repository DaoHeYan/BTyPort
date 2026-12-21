package io.github.daoheyan.btyport.keys

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import io.github.daoheyan.btyport.hid.HidConsumerSender
import io.github.daoheyan.btyport.hid.HidKeyboardSender

/**
 * 把按鈕觸控事件綁定到 HID sender 的 helper。
 *
 * 綁法：
 * - [bindHold] — 按住即按、放開即放
 * - [bindHoldWithDelay] — 按住要超過 [pressDelayMs] 才送出（避免快速滑過誤觸），
 *   並在手指滑出按鈕邊界時自動釋放
 * - [bindRemoteKey] — 遙控鍵 mode-aware 綁定（SPP / HID / Consumer）
 */
object KeyButtonBinder {

    @SuppressLint("ClickableViewAccessibility")
    fun bindHold(
        view: View,
        keyCode: Byte,
        keyboard: HidKeyboardSender,
        modifierProvider: () -> Byte = { 0 },
        onPress: () -> Unit = {},
    ) {
        var gesture: ((() -> Unit) -> Boolean)? = null
        var activePointerId = MotionEvent.INVALID_POINTER_ID
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = event.getPointerId(0)
                    onPress()
                    gesture = keyboard.captureGesture()
                    gesture?.invoke { keyboard.pressKey(keyCode, modifierProvider()) }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == activePointerId) {
                        gesture?.invoke { keyboard.releaseKey() }
                        gesture = null
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                    }
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    gesture?.invoke { keyboard.releaseKey() }
                    gesture = null
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                }
            }
            true
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun bindHoldWithDelay(
        view: View,
        keyCode: Byte,
        keyboard: HidKeyboardSender,
        modifierProvider: () -> Byte = { 0 },
        pressDelayMs: Long = 50L,
        onPress: () -> Unit = {},
    ) {
        var gestureActive = false
        var downSent = false
        var activePointerId = MotionEvent.INVALID_POINTER_ID
        var pendingPress: Runnable? = null
        var gesture: ((() -> Unit) -> Boolean)? = null

        fun cancelPendingPress(v: View) {
            pendingPress?.let(v::removeCallbacks)
            pendingPress = null
        }

        fun releaseIfNeeded() {
            if (downSent) gesture?.invoke { keyboard.releaseKey() }
            downSent = false
        }

        fun finishPrimaryRelease(v: View) {
            val shouldTap = gestureActive && !downSent
            gestureActive = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            v.isPressed = false
            cancelPendingPress(v)
            if (shouldTap) {
                gesture?.invoke {
                    onPress()
                    keyboard.tapKey(keyCode, modifierProvider())
                }
            } else {
                releaseIfNeeded()
            }
            gesture = null
        }

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelPendingPress(v)
                    releaseIfNeeded()
                    activePointerId = event.getPointerId(0)
                    gesture = keyboard.captureGesture()
                    val acceptedGesture = gesture
                    gestureActive = true
                    v.isPressed = true
                    pendingPress = Runnable {
                        pendingPress = null
                        if (gestureActive && v.isPressed && gesture === acceptedGesture) {
                            downSent = acceptedGesture?.invoke {
                                onPress()
                                keyboard.pressKey(keyCode, modifierProvider())
                            } == true
                        }
                    }.also { v.postDelayed(it, pressDelayMs) }
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val x = event.getX(idx)
                        val y = event.getY(idx)
                        // 手指滑出按鈕邊界 → 立刻取消按下狀態
                        if (x < 0 || x > v.width || y < 0 || y > v.height) {
                            gestureActive = false
                            activePointerId = MotionEvent.INVALID_POINTER_ID
                            v.isPressed = false
                            cancelPendingPress(v)
                            releaseIfNeeded()
                            gesture = null
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == activePointerId) {
                        finishPrimaryRelease(v)
                    }
                }
                MotionEvent.ACTION_UP -> finishPrimaryRelease(v)
                MotionEvent.ACTION_CANCEL -> {
                    gestureActive = false
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    v.isPressed = false
                    cancelPendingPress(v)
                    releaseIfNeeded()
                    gesture = null
                }
            }
            true
        }
    }

    /**
     * 遙控鍵的 mode-aware 綁定，按下時依優先序選路：
     *
     *  1. **SPP**：[sppKey] 非 null 且 [sppSend] 成功 → Helper SendInput 注入（單發 tap，
     *     無按住重複）。PTP 模式描述符無 Consumer collection、鍵盤頁音量在 Windows 又
     *     不可靠——雙系統（Linux 開 PTP + Windows）機器上這是唯一可靠的音量/媒體路徑。
     *  2. **PTP 模式**：改送鍵盤鍵（[kbdKey] + [kbdMod] modifier 位元；Linux 對映成對應
     *     KEY_*）。按住期間靠 host 的按鍵重複達成連續效果，放開即釋放（all-zero report）。
     *  3. **一般（combo）模式**：走 Consumer（跨 OS、TV 適用）。
     *
     * PTP 對映：Vol+ kbdKey=0x80、Vol- 0x81、Home modifier=GUI(0x08)、Back Esc(0x29)、
     * PlayPause Space(0x2C)、Power L(0x0F)+GUI → Super+L 鎖定螢幕。
     */
    @SuppressLint("ClickableViewAccessibility")
    fun bindRemoteKey(
        view: View?,
        kbdKey: Byte,
        kbdMod: Byte,
        consumerCode: Int,
        keyboard: HidKeyboardSender,
        consumer: HidConsumerSender,
        isPtp: () -> Boolean,
        sppKey: String? = null,
        sppSend: (String) -> Boolean = { false },
        onPress: () -> Unit = {},
        ordered: Boolean = false,
        captureSppSend: ((String) -> (() -> Boolean)?)? = null,
    ) {
        // DOWN 走了 SPP（單發 tap）時，對應的 UP 不可再 release HID——會送出一筆
        // 多餘的 all-zero report，且可能把同時按住的另一顆 HID 遙控鍵提早放開。
        var downWentSpp = false
        var activePointerId = MotionEvent.INVALID_POINTER_ID
        var release: (() -> Unit)? = null
        view?.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = event.getPointerId(0)
                    onPress()
                    release = null
                    if (ordered) {
                        val keyboardOwner = keyboard.captureGesture()
                        val consumerOwner = consumer.captureGesture()
                        val useKeyboard = isPtp()
                        val media = sppKey?.let { key ->
                            if (captureSppSend != null) captureSppSend(key) else ({ sppSend(key) })
                        }
                        val wentSpp = java.util.concurrent.atomic.AtomicBoolean(false)
                        val releaseFallback = java.util.concurrent.atomic.AtomicBoolean(false)
                        keyboardOwner {
                            keyboard.launchInput(queueWaitMs = HidKeyboardSender.NAVIGATION_QUEUE_WAIT_MS) {
                                if (releaseFallback.get()) return@launchInput
                                val sentSpp = media?.invoke() == true
                                wentSpp.set(sentSpp)
                                if (!sentSpp) {
                                    if (releaseFallback.get()) return@launchInput
                                    if (useKeyboard) {
                                        keyboard.suspendPressKey(kbdKey, kbdMod)
                                        if (releaseFallback.get()) keyboard.suspendReleaseKey()
                                    } else {
                                        consumerOwner { consumer.press(consumerCode) }
                                        if (releaseFallback.get()) consumerOwner { consumer.release(consumerCode) }
                                        consumer.awaitInputIdle()
                                    }
                                }
                            }
                        }
                        release = {
                            val enqueued = keyboardOwner {
                                keyboard.launchInput(
                                    release = true,
                                    onRejected = {
                                        releaseFallback.set(true)
                                        if (!wentSpp.get() && !useKeyboard) {
                                            consumerOwner { consumer.release(consumerCode) }
                                        }
                                    },
                                ) {
                                    if (!wentSpp.get()) {
                                        if (useKeyboard) keyboard.suspendReleaseKey()
                                        else {
                                            consumerOwner { consumer.release(consumerCode) }
                                            consumer.awaitInputIdle()
                                        }
                                    }
                                }
                            }
                            if (!enqueued) {
                                releaseFallback.set(true)
                                if (!wentSpp.get() && !useKeyboard) {
                                    consumerOwner { consumer.release(consumerCode) }
                                }
                            }
                            Unit
                        }
                        downWentSpp = false // UP must enqueue the captured ordered release.
                        return@setOnTouchListener true
                    }
                    downWentSpp = sppKey != null && sppSend(sppKey)
                    if (!downWentSpp) {
                        if (isPtp()) {
                            val gesture = keyboard.captureGesture()
                            gesture { keyboard.pressKey(kbdKey, kbdMod) }
                            release = { gesture { keyboard.releaseKey() }; Unit }
                        } else {
                            val gesture = consumer.captureGesture()
                            gesture { consumer.press(consumerCode) }
                            release = { gesture { consumer.release(consumerCode) }; Unit }
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP ->
                    if (event.getPointerId(event.actionIndex) == activePointerId) {
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        if (!downWentSpp) {
                            release?.invoke()
                            release = null
                        }
                    }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (!downWentSpp) {
                        release?.invoke()
                        release = null
                    }
                }
            }
            true
        }
    }
}
