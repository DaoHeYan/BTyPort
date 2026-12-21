package io.github.daoheyan.btyport.hid

import android.view.MotionEvent
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 觸控板手勢辨識，把 MotionEvent 翻譯成 [MouseSink] 呼叫。
 *
 * 支援：
 * - 單指拖曳：移動游標
 * - 雙指上下滑：滾輪
 * - 邊緣捲動（右側 15% 寬度）：滾輪（可關）
 * - 短按（<250ms）：左鍵點擊；雙指短按：右鍵點擊
 * - 長按（>500ms）單指：右鍵點擊（可關）
 * - 雙擊不放（double-tap-and-hold）：進入「選取/拖曳」模式 → 自動按住左鍵移動，
 *   手指放開即釋放
 * - 拖曳模式中手指停在邊緣：游標自動朝該方向繼續移動（可關）
 *
 * 一般 TouchPad 與 TV TouchPad 共用此類別，差異透過 [Config] 表達。
 *
 * @param mouse 滑鼠 sink
 * @param isConnected 連線檢查（未連線時略過所有事件）
 * @param scope 用於邊緣自動移動的計時 coroutine（通常傳 lifecycleScope）
 * @param config 行為旗標
 */
class TouchPadGestureHandler(
    private val mouse: MouseSink,
    private val isConnected: () -> Boolean,
    private val scope: CoroutineScope,
    private val config: Config = Config(),
) : View.OnTouchListener {

    private var gestureMouse: MouseSink = mouse.captureSession()
    private var pendingClickMouse: MouseSink? = null
    private var withheldFirstClickMouse: MouseSink? = null

    /** Called before sender reset on pause, disconnect and mode replacement. */
    fun reset() {
        if (isDragging || twoFingerLock == TwoFingerLock.PINCH) gestureMouse.releaseSession()
        cancelPendingFirstClick(fire = false)
        withheldFirstClickMouse = null
        pendingDoubleTapHoldJob?.cancel()
        pendingDoubleTapHoldJob = null
        inPotentialDoubleTap = false
        stopEdgePan()
        stopScrollFling()
        isDragging = false
        dragPointerId = MotionEvent.INVALID_POINTER_ID
        pointerMoveStarted = false
        consumedByFlingBrake = false
        suppressSingleFingerUntilUp = false
        twoFingerLock = TwoFingerLock.UNDECIDED
        scrollAxis = ScrollAxis.NONE
        scrollAxisAccumX = 0f; scrollAxisAccumY = 0f
        scrollAxisTravel = 0f
        scrollRemainX = 0f; scrollRemainY = 0f
        scrollVelX = 0f; scrollVelY = 0f
        lastScrollMoveTime = 0L
        lastMoveTime = 0L
        smoothedMoveSpeed = 0f
        lastTapEndTime = 0L
        remainDx = 0f; remainDy = 0f
    }

    data class Config(
        /** 右側 15% 寬度單指上下滑變成滾輪 */
        val enableEdgeScrolling: Boolean = true,
        /** 單指長按 >500ms 觸發右鍵 */
        val enableLongPressRightClick: Boolean = true,
        /** 雙擊不放進入拖曳模式（macOS-style drag-lock） */
        val enableDoubleTapDrag: Boolean = true,
        /** 拖曳模式中手指停在邊緣，游標自動朝邊緣方向繼續移動 */
        val enableEdgeAutoPan: Boolean = true,
        /** 移動量基準倍率（每 1dp 手指位移對應的遠端游標單位；440dpi 下等效原 1.5× px） */
        val moveUnitsPerDp: Float = 4.125f,
        /** 短按判定上限 (ms) */
        val shortTapMaxMs: Long = 250L,
        /** 長按判定下限 (ms) */
        val longPressMinMs: Long = 500L,
        /**
         * 雙擊兩次點擊間最大間隔 (ms)。
         * 注意：此值同時是「單擊延遲送出」的時間（為了等待第二次 tap 來取消），
         * 所以越小單擊越靈敏，但雙擊要按越快才認得出。
         * 180ms 是經驗平衡值；想更靈敏可調 120-150；想更寬容可調 220-260。
         */
        val doubleTapMaxIntervalMs: Long = 180L,
        /** 雙擊兩次點擊位置最大距離（像素） */
        val doubleTapMaxDistPx: Float = 60f,
        /** 邊緣自動移動觸發區寬度（占 view 寬高比例） */
        val edgeAutoPanZoneRatio: Float = 0.08f,
        /** 邊緣自動移動最大速度（每 tick 的位移量） */
        val edgeAutoPanMaxSpeed: Int = 18,
        /** 邊緣自動移動 tick 間隔 (ms) */
        val edgeAutoPanTickMs: Long = 16L,
        /** 移動視為「有效拖曳」的位移門檻（像素） */
        val moveThreshold: Float = 10f,
        /** 單指移動啟用速度加速度曲線（慢移精準、快甩跨螢幕） */
        val enablePointerAcceleration: Boolean = true,
        /** 雙指捲動放開後啟用慣性滑行（碰到觸控板立即煞車） */
        val enableScrollFling: Boolean = true,
        /** 螢幕密度（px/dp），用於加速度曲線與慣性門檻的 DPI 無關計算 */
        val density: Float = 1f,
        /** 捲動慣性 tick 間隔 (ms) */
        val scrollFlingTickMs: Long = 16L,
        /** 高解析度捲動靈敏度（每 1dp 手指位移對應的 Win32 WHEEL_DELTA 單位；120 = 傳統滾輪 1 格） */
        val fineScrollUnitsPerDp: Float = 12f,
    )

    /** 拖曳模式：true 時單指移動會以「按住左鍵」狀態送出。可由外部按鈕或雙擊切換。 */
    var isDragging: Boolean = false
    private var dragPointerId: Int = MotionEvent.INVALID_POINTER_ID

    private var lastX = 0f
    private var lastY = 0f
    private var lastScrollY = 0f
    private var lastMoveTime = 0L
    private var smoothedMoveSpeed = 0f
    private var pointerMoveStarted = false
    private var consumedByFlingBrake = false

    // 累積小數位移殘量，避免 .toInt() 把 <1px 的細微移動直接吃掉造成黏手感
    private var remainDx = 0f
    private var remainDy = 0f

    // 雙指手勢鎖（gesture lock）：第二指落下後先進入 UNDECIDED 觀察期，
    // 用兩指方向向量判定 SCROLL 或 PINCH，鎖定後不再切換直到雙指離開。
    private enum class TwoFingerLock { UNDECIDED, SCROLL, PINCH }
    private enum class ScrollAxis { NONE, VERTICAL, HORIZONTAL, FREE }
    private var twoFingerLock = TwoFingerLock.UNDECIDED
    private var scrollAxis = ScrollAxis.NONE
    private var scrollAxisAccumX = 0f
    private var scrollAxisAccumY = 0f
    private var scrollAxisTravel = 0f
    private var scrollRemainX = 0f
    private var scrollRemainY = 0f
    private var scrollVelX = 0f
    private var scrollVelY = 0f
    private var lastScrollMoveTime = 0L
    private var scrollFlingJob: Job? = null
    // 一旦進入多指手勢，直到全部手指抬起前都抑制單指移動，避免兩指不同步離手造成游標跳動
    private var suppressSingleFingerUntilUp = false
    private var pinchInitialDistance = 0f
    private var p0StartX = 0f; private var p0StartY = 0f
    private var p1StartX = 0f; private var p1StartY = 0f

    private var startXDown = 0f
    private var startYDown = 0f
    private var startTime = 0L
    private var maxPointers = 1
    private var hasSignificantMovement = false
    private var isEdgeScrolling = false

    // 雙擊偵測：記錄上一次「短按結束」的時間與位置
    private var lastTapEndTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    // 邊緣自動移動的計時器與當前速度
    private var edgePanJob: Job? = null
    private var edgePanDx = 0
    private var edgePanDy = 0

    // 第一次點擊的延遲送出 job：若雙擊偵測命中，會被取消掉，避免「click+click」
    // 被 host 解讀成雙擊（例如 Windows 會把它當成「開啟」而不是拖曳）
    private var pendingFirstClickJob: Job? = null

    // 第二次 tap 「待定」狀態：是真雙擊還是雙擊不放（drag）尚未決定。
    // 期間內若手指放開且短促 → 真雙擊（補送兩次 click）；
    // 期間內若移動 / 持續按超過 shortTapMaxMs → 進入拖曳模式。
    private var pendingDoubleTapHoldJob: Job? = null
    private var inPotentialDoubleTap = false

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (!isConnected()) { reset(); return true }
        if (!gestureMouse.isCurrent()) {
            reset()
            if (event.actionMasked != MotionEvent.ACTION_DOWN) return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) gestureMouse = mouse.captureSession()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleDown(v, event)
            MotionEvent.ACTION_POINTER_DOWN -> handlePointerDown(event)
            MotionEvent.ACTION_POINTER_UP -> handlePointerUp(event)
            MotionEvent.ACTION_MOVE -> handleMove(v, event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handleUpOrCancel(event)
                // 給無障礙服務一個明確的 click 訊號（觸控板表現上「整體」就是一個可點擊的元件）
                if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            }
        }
        return true
    }

    private fun handleDown(v: View, event: MotionEvent) {
        consumedByFlingBrake = stopScrollFling()
        dragPointerId = event.getPointerId(0)
        lastX = event.x; lastY = event.y
        remainDx = 0f; remainDy = 0f
        startXDown = event.x; startYDown = event.y
        maxPointers = 1
        startTime = System.currentTimeMillis()
        lastMoveTime = startTime
        smoothedMoveSpeed = 0f
        pointerMoveStarted = false
        hasSignificantMovement = false
        suppressSingleFingerUntilUp = false
        scrollAxis = ScrollAxis.NONE
        scrollAxisAccumX = 0f; scrollAxisAccumY = 0f
        scrollAxisTravel = 0f
        scrollRemainX = 0f; scrollRemainY = 0f
        scrollVelX = 0f; scrollVelY = 0f
        lastScrollMoveTime = 0L
        isEdgeScrolling = !isDragging && config.enableEdgeScrolling && event.x > (v.width * 0.85f)
        if (isEdgeScrolling) lastScrollY = event.y

        // 雙擊不放偵測：若距離上一次短按結束在時間與空間範圍內，進入拖曳模式；
        // 否則任何先前延遲送出的 click 立即觸發（避免拖到下一個手勢內亂插事件）
        if (config.enableDoubleTapDrag && !isDragging) {
            val dt = startTime - lastTapEndTime
            val dist = max(abs(event.x - lastTapX), abs(event.y - lastTapY))
            val isDoubleTap = dt in 1..config.doubleTapMaxIntervalMs &&
                dist <= config.doubleTapMaxDistPx
            if (isDoubleTap) {
                // 暫不馬上進 drag：等第二次 tap 的 UP 或超時來決定真雙擊 vs 拖曳。
                isEdgeScrolling = false
                withheldFirstClickMouse = pendingClickMouse
                cancelPendingFirstClick(fire = false)
                inPotentialDoubleTap = true
                pendingDoubleTapHoldJob?.cancel()
                val acceptedMouse = gestureMouse
                val downPointerId = dragPointerId
                pendingDoubleTapHoldJob = scope.launch {
                    delay(config.shortTapMaxMs)
                    if (acceptedMouse.isCurrent() && inPotentialDoubleTap && !isDragging) {
                        // 第二次 tap 按住超過 shortTapMaxMs 仍未放 → 視為 drag-lock
                        inPotentialDoubleTap = false
                        isEdgeScrolling = false
                        withheldFirstClickMouse = null
                        dragPointerId = downPointerId
                        hasSignificantMovement = true
                        isDragging = true
                        acceptedMouse.update(0, 0, true, false, 0)
                    }
                }
            } else {
                withheldFirstClickMouse = null
                cancelPendingFirstClick(fire = true)
            }
        }
    }

    private fun resetTwoFingerState() {
        twoFingerLock = TwoFingerLock.UNDECIDED
        scrollAxis = ScrollAxis.NONE
        scrollAxisAccumX = 0f; scrollAxisAccumY = 0f
        scrollAxisTravel = 0f
        scrollVelX = 0f; scrollVelY = 0f
        lastScrollMoveTime = 0L
    }

    private fun anchorTwoFingers(event: MotionEvent, i0: Int, i1: Int) {
        lastX = (event.getX(i0) + event.getX(i1)) / 2f
        lastY = (event.getY(i0) + event.getY(i1)) / 2f
        lastScrollY = lastY
        val dx = event.getX(i0) - event.getX(i1)
        val dy = event.getY(i0) - event.getY(i1)
        pinchInitialDistance = kotlin.math.sqrt(dx * dx + dy * dy)
        p0StartX = event.getX(i0); p0StartY = event.getY(i0)
        p1StartX = event.getX(i1); p1StartY = event.getY(i1)
        resetTwoFingerState()
    }

    private fun handlePointerDown(event: MotionEvent) {
        maxPointers = max(maxPointers, event.pointerCount)
        if (isDragging) return
        stopScrollFling()
        if (event.pointerCount >= 2) {
            suppressSingleFingerUntilUp = true
            isEdgeScrolling = false
            if (inPotentialDoubleTap) {
                pendingDoubleTapHoldJob?.cancel()
                pendingDoubleTapHoldJob = null
                inPotentialDoubleTap = false
                withheldFirstClickMouse?.also { withheldFirstClickMouse = null }?.let {
                    if (it.isCurrent()) it.click(true)
                }
            }
        }
        if (event.pointerCount == 2) {
            anchorTwoFingers(event, 0, 1)
        } else if (event.pointerCount > 2) {
            if (twoFingerLock == TwoFingerLock.PINCH) gestureMouse.pinchEnd()
            resetTwoFingerState()
        }
    }

    private fun handlePointerUp(event: MotionEvent) {
        val upIndex = event.actionIndex
        if (isDragging) {
            if (event.getPointerId(upIndex) != dragPointerId) return
            isDragging = false
            hasSignificantMovement = true
            dragPointerId = MotionEvent.INVALID_POINTER_ID
            lastTapEndTime = 0L
            stopEdgePan()
            suppressSingleFingerUntilUp = true
            gestureMouse.update(0, 0, false, false, 0)
            return
        }
        if (event.pointerCount == 2) {
            // 兩指變一指：保留 suppressSingleFingerUntilUp 直到全部離手，避免殘指造成游標漂移
            val remainingIndex = if (upIndex == 0) 1 else 0
            lastX = event.getX(remainingIndex)
            lastY = event.getY(remainingIndex)
            when (twoFingerLock) {
                TwoFingerLock.PINCH -> gestureMouse.pinchEnd()
                TwoFingerLock.SCROLL -> maybeStartScrollFling()
                TwoFingerLock.UNDECIDED -> Unit
            }
            twoFingerLock = TwoFingerLock.UNDECIDED
            scrollAxis = ScrollAxis.NONE
        } else if (event.pointerCount == 3) {
            var i0 = -1
            var i1 = -1
            for (i in 0 until event.pointerCount) {
                if (i == upIndex) continue
                if (i0 < 0) i0 = i else i1 = i
            }
            if (i0 >= 0 && i1 >= 0) anchorTwoFingers(event, i0, i1)
        }
    }

    private fun handleMove(v: View, event: MotionEvent) {
        val activeIdx = if (isDragging && dragPointerId != MotionEvent.INVALID_POINTER_ID) {
            event.findPointerIndex(dragPointerId).takeIf { it >= 0 } ?: 0
        } else 0
        val activeX = event.getX(activeIdx)
        val activeY = event.getY(activeIdx)
        if (abs(activeX - startXDown) > config.moveThreshold ||
            abs(activeY - startYDown) > config.moveThreshold
        ) {
            hasSignificantMovement = true
            // 第二次 tap 在待定期間移動 → 立刻進 drag 模式
            if (inPotentialDoubleTap && !isDragging) {
                pendingDoubleTapHoldJob?.cancel()
                inPotentialDoubleTap = false
                isEdgeScrolling = false
                withheldFirstClickMouse = null
                isDragging = true
                gestureMouse.update(0, 0, true, false, 0)
            }
        }
        if (isDragging) {
            singleFingerMove(activeX, activeY)
        } else {
            when (event.pointerCount) {
                1 -> if (!suppressSingleFingerUntilUp && !inPotentialDoubleTap) {
                    if (isEdgeScrolling) singleFingerEdgeScroll(event) else singleFingerMove(activeX, activeY)
                }
                2 -> twoFingerGestures(v, event)
            }
        }
        // 拖曳模式中檢查邊緣自動移動
        updateEdgeAutoPan(v, activeX, activeY)
    }

    private fun singleFingerEdgeScroll(event: MotionEvent) {
        val dy = event.y - lastScrollY
        lastScrollY = event.y
        val safeDensity = if (config.density > 0f) config.density else 1f
        val unitsPerPx = config.fineScrollUnitsPerDp / safeDensity
        val rawV = -dy * unitsPerPx + scrollRemainY
        val vDelta = rawV.toInt()
        scrollRemainY = rawV - vDelta
        if (vDelta != 0) {
            gestureMouse.scrollFine(vDelta, 0)
        }
    }

    private fun singleFingerMove(x: Float, y: Float) {
        val safeDensity = if (config.density > 0f) config.density else 1f
        if (!pointerMoveStarted && !isDragging) {
            // 輕點死區：避免點擊按鈕或雙指落下時間差造成游標先微飄
            val deadzone = minOf(config.moveThreshold, MOVE_DEADZONE_DP * safeDensity)
            val distFromDown = kotlin.math.hypot(
                (x - startXDown).toDouble(),
                (y - startYDown).toDouble(),
            ).toFloat()
            if (distFromDown < deadzone) return
            pointerMoveStarted = true
            lastX = x
            lastY = y
            lastMoveTime = System.currentTimeMillis()
            return
        }
        val now = System.currentTimeMillis()
        val dt = if (lastMoveTime > 0L) now - lastMoveTime else 16L
        lastMoveTime = now
        val deltaX = x - lastX
        val deltaY = y - lastY
        val accel = if (config.enablePointerAcceleration) {
            val instantSpeed = PointerAcceleration.speedDpPerMs(deltaX, deltaY, dt, config.density)
            smoothedMoveSpeed = if (smoothedMoveSpeed == 0f) {
                instantSpeed
            } else {
                smoothedMoveSpeed * (1f - MOVE_SPEED_SMOOTH_ALPHA) + instantSpeed * MOVE_SPEED_SMOOTH_ALPHA
            }
            PointerAcceleration.gainForSpeed(smoothedMoveSpeed)
        } else 1f
        val scale = (config.moveUnitsPerDp / safeDensity) * accel
        val rawDx = deltaX * scale + remainDx
        val rawDy = deltaY * scale + remainDy
        val sendDx = rawDx.toInt()
        val sendDy = rawDy.toInt()
        remainDx = rawDx - sendDx
        remainDy = rawDy - sendDy
        if (sendDx != 0 || sendDy != 0) {
            gestureMouse.update(sendDx, sendDy, isDragging, false, 0, 0)
        }
        lastX = x; lastY = y
    }

    // 手指座標 → 觸控板正規化座標（0..10000）。pinch 送原始軌跡用。
    private fun normX(v: View, x: Float): Int =
        if (v.width <= 0) 0 else ((x / v.width) * 10000f).toInt().coerceIn(0, 10000)
    private fun normY(v: View, y: Float): Int =
        if (v.height <= 0) 0 else ((y / v.height) * 10000f).toInt().coerceIn(0, 10000)

    private fun sendPinchUpdate(v: View, event: MotionEvent) = gestureMouse.pinchUpdate(
        normX(v, event.getX(0)), normY(v, event.getY(0)),
        normX(v, event.getX(1)), normY(v, event.getY(1)),
    )

    private fun twoFingerGestures(v: View, event: MotionEvent) {
        if (event.pointerCount < 2) return
        val currentPinchDist = distanceBetweenTwoPointers(event)

        // ---- Phase 1：UNDECIDED 觀察期，用方向向量決定 SCROLL or PINCH ----
        val safeDensity = if (config.density > 0f) config.density else 1f
        if (twoFingerLock == TwoFingerLock.UNDECIDED) {
            val v0x = event.getX(0) - p0StartX; val v0y = event.getY(0) - p0StartY
            val v1x = event.getX(1) - p1StartX; val v1y = event.getY(1) - p1StartY
            val m0 = kotlin.math.sqrt(v0x * v0x + v0y * v0y)
            val m1 = kotlin.math.sqrt(v1x * v1x + v1y * v1y)
            val observeMinPx = TWO_FINGER_OBSERVE_MIN_DP * safeDensity
            // 兩指都要動到一定量才判定，避免單指誤觸抖動就 lock
            if (m0 < observeMinPx || m1 < observeMinPx) {
                // 同步 scroll 中心起點（避免 lock 後第一幀爆衝）
                lastX = (event.getX(0) + event.getX(1)) / 2f
                lastY = (event.getY(0) + event.getY(1)) / 2f
                return
            }
            val cos = (v0x * v1x + v0y * v1y) / (m0 * m1)
            // cos > 0.5  (≈夾角<60°)  → 同方向 → SCROLL
            // cos < -0.3 (≈夾角>107°) → 反方向 → PINCH
            // 介於兩者之間則用距離變化量再判一次
            val pinchDelta = currentPinchDist - pinchInitialDistance
            twoFingerLock = when {
                cos > 0.5f -> TwoFingerLock.SCROLL
                cos < -0.3f -> TwoFingerLock.PINCH
                abs(pinchDelta) > PINCH_FALLBACK_DELTA_DP * safeDensity -> TwoFingerLock.PINCH
                else -> TwoFingerLock.SCROLL
            }
            if (twoFingerLock == TwoFingerLock.PINCH) {
                // begin 用兩指的起始位置（pointer down 當下記的），update 再帶當前位置
                gestureMouse.pinchBegin(
                    normX(v, p0StartX), normY(v, p0StartY),
                    normX(v, p1StartX), normY(v, p1StartY),
                )
                sendPinchUpdate(v, event)
            } else {
                lastX = (event.getX(0) + event.getX(1)) / 2f
                lastY = (event.getY(0) + event.getY(1)) / 2f
            }
            return
        }

        // ---- Phase 2：鎖定後不再切換 ----
        if (twoFingerLock == TwoFingerLock.PINCH) {
            sendPinchUpdate(v, event)
            return
        }

        // SCROLL：主軸鎖定 + 高解析度平滑捲動（Win32 WHEEL_DELTA 單位）+ 記錄慣性速度
        val currentX = (event.getX(0) + event.getX(1)) / 2f
        val currentY = (event.getY(0) + event.getY(1)) / 2f
        val rawDx = currentX - lastX
        val rawDy = currentY - lastY
        lastX = currentX
        lastY = currentY
        val lockConfirmDist = 18f * safeDensity
        if (scrollAxis == ScrollAxis.NONE) {
            scrollAxisAccumX += rawDx
            scrollAxisAccumY += rawDy
            scrollAxisTravel += kotlin.math.hypot(rawDx.toDouble(), rawDy.toDouble()).toFloat()
            if (scrollAxisTravel >= lockConfirmDist) {
                val absX = abs(scrollAxisAccumX)
                val absY = abs(scrollAxisAccumY)
                scrollAxis = when {
                    absY >= absX * 2.0f -> {
                        scrollVelX = 0f
                        scrollRemainX = 0f
                        ScrollAxis.VERTICAL
                    }
                    absX >= absY * 2.0f -> {
                        scrollVelY = 0f
                        scrollRemainY = 0f
                        ScrollAxis.HORIZONTAL
                    }
                    else -> ScrollAxis.FREE
                }
            }
        }
        val effDx = if (scrollAxis == ScrollAxis.VERTICAL) 0f else rawDx
        val effDy = if (scrollAxis == ScrollAxis.HORIZONTAL) 0f else rawDy
        val now = System.currentTimeMillis()
        if (lastScrollMoveTime > 0L) {
            val dt = (now - lastScrollMoveTime).coerceIn(4L, 50L).toFloat()
            val alpha = 0.45f
            scrollVelX = scrollVelX * (1f - alpha) + (effDx / dt) * alpha
            scrollVelY = scrollVelY * (1f - alpha) + (effDy / dt) * alpha
        }
        lastScrollMoveTime = now
        val unitsPerPx = config.fineScrollUnitsPerDp / safeDensity
        // Win32 MOUSEEVENTF_HWHEEL 正值代表視窗往右捲（內容往左），取負號讓左右與上下一致採自然捲動
        val fineX = -effDx * unitsPerPx + scrollRemainX
        val fineY = effDy * unitsPerPx + scrollRemainY
        val hDelta = fineX.toInt()
        val vDelta = fineY.toInt()
        scrollRemainX = if (scrollAxis == ScrollAxis.VERTICAL) 0f else fineX - hDelta
        scrollRemainY = if (scrollAxis == ScrollAxis.HORIZONTAL) 0f else fineY - vDelta
        if (vDelta != 0 || hDelta != 0) {
            gestureMouse.scrollFine(vDelta, hDelta)
        }
    }

    private fun distanceBetweenTwoPointers(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun handleUpOrCancel(event: MotionEvent) {
        val isUp = event.actionMasked == MotionEvent.ACTION_UP
        val duration = System.currentTimeMillis() - startTime

        // 雙擊待定中放開：若短促無移動 → 真雙擊，補送兩次 click；
        // 若剛好超過 shortTapMaxMs 或被 ACTION_CANCEL 打斷，補送被延後的第一下 click。
        if (inPotentialDoubleTap) {
            pendingDoubleTapHoldJob?.cancel()
            pendingDoubleTapHoldJob = null
            val wasPending = inPotentialDoubleTap
            inPotentialDoubleTap = false
            val withheld = withheldFirstClickMouse
            withheldFirstClickMouse = null
            if (wasPending && isUp && !hasSignificantMovement && duration < config.shortTapMaxMs) {
                gestureMouse.click(true)
                gestureMouse.click(true)
                // 清零 lastTapEndTime，避免 180ms 內超快三擊把第 3 下又誤判成雙擊（送出 4 下）
                lastTapEndTime = 0L
                dragPointerId = MotionEvent.INVALID_POINTER_ID
                suppressSingleFingerUntilUp = false
                // 阻止下方再走一次短按邏輯造成第三次 click
                stopEdgePan()
                isEdgeScrolling = false
                return
            }
            if (withheld != null && withheld.isCurrent()) {
                withheld.click(true)
                hasSignificantMovement = true
                lastTapEndTime = 0L
            }
        }

        if (!hasSignificantMovement && isUp && !consumedByFlingBrake) {
            when {
                duration < config.shortTapMaxMs -> when (maxPointers) {
                    1 -> if (!isDragging) {
                        // 啟用雙擊拖曳時：第一次 click 延遲送出，等待第二次 tap 取消；
                        // 否則維持原本立即送出（TV TouchPad 設定即走這條）
                        if (config.enableDoubleTapDrag) scheduleDeferredFirstClick()
                        else gestureMouse.click(true)
                    }
                    2 -> gestureMouse.click(false)
                }
                config.enableLongPressRightClick &&
                    !isDragging &&
                    duration > config.longPressMinMs &&
                    maxPointers == 1 -> gestureMouse.click(false)
            }
        }
        // 為下一次 DOWN 提供雙擊判定基準（只在有效短按時才更新）
        if (isUp && !hasSignificantMovement && !consumedByFlingBrake && duration < config.shortTapMaxMs && maxPointers == 1) {
            lastTapEndTime = System.currentTimeMillis()
            lastTapX = event.x
            lastTapY = event.y
        }

        stopEdgePan()
        isEdgeScrolling = false
        pointerMoveStarted = false
        consumedByFlingBrake = false
        suppressSingleFingerUntilUp = false
        when (twoFingerLock) {
            TwoFingerLock.PINCH -> gestureMouse.pinchEnd()
            TwoFingerLock.SCROLL -> if (isUp) maybeStartScrollFling()
            TwoFingerLock.UNDECIDED -> Unit
        }
        twoFingerLock = TwoFingerLock.UNDECIDED
        scrollAxis = ScrollAxis.NONE
        if (isDragging) {
            isDragging = false
            lastTapEndTime = 0L
            gestureMouse.update(0, 0, false, false, 0)
        }
        dragPointerId = MotionEvent.INVALID_POINTER_ID
    }

    /** 拖曳模式中，根據手指與邊緣的距離決定是否啟動 / 更新 / 停止自動移動。 */
    private fun updateEdgeAutoPan(v: View, x: Float, y: Float) {
        if (!config.enableEdgeAutoPan || !isDragging) {
            stopEdgePan()
            return
        }
        val maxSpeed = config.edgeAutoPanMaxSpeed
        val dx = EdgePanVelocity.axis(x, v.width, config.edgeAutoPanZoneRatio, maxSpeed)
        val dy = EdgePanVelocity.axis(y, v.height, config.edgeAutoPanZoneRatio, maxSpeed)

        edgePanDx = dx
        edgePanDy = dy

        if (dx == 0 && dy == 0) {
            stopEdgePan()
        } else if (edgePanJob == null) {
            val acceptedMouse = gestureMouse
            edgePanJob = scope.launch {
                while (isActive && acceptedMouse.isCurrent()) {
                    val cdx = edgePanDx
                    val cdy = edgePanDy
                    if (cdx == 0 && cdy == 0) break
                    acceptedMouse.update(cdx, cdy, isDragging, false, 0, 0)
                    delay(config.edgeAutoPanTickMs)
                }
                edgePanJob = null
            }
        }
    }

    /** 排程延遲送出的左鍵 click，等待雙擊窗口期過去若無第二次 tap 才真正觸發。 */
    internal fun scheduleDeferredFirstClick() {
        pendingFirstClickJob?.cancel()
        val acceptedMouse = gestureMouse
        pendingClickMouse = acceptedMouse
        pendingFirstClickJob = scope.launch {
            delay(config.doubleTapMaxIntervalMs)
            acceptedMouse.click(true)
            pendingClickMouse = null
            pendingFirstClickJob = null
        }
    }

    /** 取消 pending click；[fire]=true 表示要立刻補送（用於非雙擊的新手勢開始時）。 */
    private fun cancelPendingFirstClick(fire: Boolean) {
        val job = pendingFirstClickJob ?: return
        job.cancel()
        pendingFirstClickJob = null
        val acceptedMouse = pendingClickMouse
        pendingClickMouse = null
        if (fire) acceptedMouse?.click(true)
    }

    private fun maybeStartScrollFling() {
        if (!config.enableScrollFling) return
        val now = System.currentTimeMillis()
        if (lastScrollMoveTime == 0L || now - lastScrollMoveTime > FLING_STALE_MS) return
        val safeDensity = if (config.density > 0f) config.density else 1f
        val startVx = scrollVelX
        val startVy = scrollVelY
        val speed = kotlin.math.hypot(startVx.toDouble(), startVy.toDouble()).toFloat()
        if (speed < FLING_MIN_START_DP_PER_MS * safeDensity) return

        stopScrollFling()
        val acceptedMouse = gestureMouse
        val tickMs = config.scrollFlingTickMs.coerceAtLeast(1L)
        val stopSpeed = FLING_STOP_DP_PER_MS * safeDensity
        val unitsPerPx = config.fineScrollUnitsPerDp / safeDensity
        scrollFlingJob = scope.launch {
            var vx = startVx
            var vy = startVy
            var remX = 0f
            var remY = 0f
            while (isActive && acceptedMouse.isCurrent()) {
                delay(tickMs)
                if (!acceptedMouse.isCurrent()) break
                vx *= FLING_FRICTION
                vy *= FLING_FRICTION
                if (kotlin.math.hypot(vx.toDouble(), vy.toDouble()).toFloat() < stopSpeed) break
                remX += -vx * tickMs * unitsPerPx
                remY += vy * tickMs * unitsPerPx
                val hDelta = remX.toInt()
                val vDelta = remY.toInt()
                if (vDelta != 0 || hDelta != 0) {
                    remX -= hDelta
                    remY -= vDelta
                    acceptedMouse.scrollFine(vDelta, hDelta)
                }
            }
            scrollFlingJob = null
        }
    }

    private fun stopScrollFling(): Boolean {
        val wasActive = scrollFlingJob?.isActive == true
        scrollFlingJob?.cancel()
        scrollFlingJob = null
        scrollVelX = 0f
        scrollVelY = 0f
        return wasActive
    }

    private fun stopEdgePan() {
        edgePanJob?.cancel()
        edgePanJob = null
        edgePanDx = 0
        edgePanDy = 0
    }

    private companion object {
        const val MOVE_DEADZONE_DP = 4f
        const val TWO_FINGER_OBSERVE_MIN_DP = 5f
        const val PINCH_FALLBACK_DELTA_DP = 12f
        const val MOVE_SPEED_SMOOTH_ALPHA = 0.35f
        const val FLING_STALE_MS = 80L
        const val FLING_MIN_START_DP_PER_MS = 0.25f
        const val FLING_STOP_DP_PER_MS = 0.05f
        const val FLING_FRICTION = 0.88f
    }

    @Suppress("unused")
    private fun clamp(v: Int, lo: Int, hi: Int) = max(lo, min(hi, v))
}
