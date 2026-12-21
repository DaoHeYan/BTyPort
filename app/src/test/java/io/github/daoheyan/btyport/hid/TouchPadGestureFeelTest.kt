package io.github.daoheyan.btyport.hid

import android.view.MotionEvent
import android.view.View
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class TouchPadGestureFeelTest {
    private data class MoveEvent(val dx: Int, val dy: Int, val left: Boolean, val right: Boolean, val wheel: Int, val hWheel: Int)
    private data class FineScrollEvent(val vDelta: Int, val hDelta: Int)

    private class RecordingMouse : MouseSink {
        var current = true
        val clicks = Collections.synchronizedList(mutableListOf<Boolean>())
        val moves = Collections.synchronizedList(mutableListOf<MoveEvent>())
        val fineScrolls = Collections.synchronizedList(mutableListOf<FineScrollEvent>())
        override fun isCurrent() = current
        override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
            moves += MoveEvent(dx, dy, left, right, wheel, hWheel)
        }
        override fun scrollFine(vDelta: Int, hDelta: Int) {
            fineScrolls += FineScrollEvent(vDelta, hDelta)
        }
        override fun click(left: Boolean) {
            clicks += left
        }
    }

    private fun twoFinger(action: Int, x0: Float, y0: Float, x1: Float, y1: Float, actionIndex: Int = 1) =
        MotionEvent(action, actionIndex, floatArrayOf(x0, x1), floatArrayOf(y0, y1))

    @Test fun rapidTripleTapSendsThreeLeftClicksNotFour() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(doubleTapMaxIntervalMs = 180, shortTapMaxMs = 250),
        )
        try {
            val view = View()
            // Tap 1
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(15)
            // Tap 2 (within 180ms -> real double tap, fires 2 clicks)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(15)
            // Tap 3 (still within 180ms of Tap 1 -> must NOT re-trigger double tap)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(220)
            assertEquals(listOf(true, true, true), mouse.clicks)
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun doubleTapHoldPastLongPressThresholdDoesNotFireRightClick() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(
                doubleTapMaxIntervalMs = 200,
                shortTapMaxMs = 40,
                longPressMinMs = 80,
                enableLongPressRightClick = true,
            ),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(15)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            // Hold stationary past both shortTapMaxMs (drag starts) and longPressMinMs (right-click threshold)
            delay(110)
            assertTrue(handler.isDragging)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            assertFalse(handler.isDragging)
            assertTrue("Held double-tap drag must not fire a right-click", mouse.clicks.isEmpty())
            assertTrue(mouse.moves.any { it.left })
            assertFalse(mouse.moves.last().left)
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun liftingOneFingerAfterTwoFingerScrollSuppressesCursorJump() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(enableScrollFling = false),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_DOWN, 400f, 400f, 500f, 400f))
            // Move both fingers down to lock SCROLL
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 430f, 500f, 430f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 460f, 500f, 460f))
            // Lift second finger, then residual first finger jitters before ACTION_UP
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_UP, 400f, 460f, 500f, 460f, actionIndex = 1))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_MOVE, 435f, 485f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 435f, 485f))
            assertTrue("Residual single finger after two-finger gesture must not move cursor",
                mouse.moves.all { it.dx == 0 && it.dy == 0 })
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun verticalTwoFingerScrollLocksAxisAgainstMinorHorizontalDrift() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(enableScrollFling = false),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_DOWN, 400f, 400f, 500f, 400f))
            // Observe phase -> lock SCROLL
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 420f, 500f, 420f))
            // Straight vertical scroll past 18dp confirmation distance -> locks VERTICAL
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 445f, 500f, 445f))
            val beforeDrift = mouse.fineScrolls.size
            // Later hand drift sideways stays suppressed once locked VERTICAL
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 412f, 480f, 512f, 480f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 428f, 520f, 528f, 520f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 428f, 520f))
            val afterLock = mouse.fineScrolls.drop(beforeDrift)
            assertTrue("Expected vertical fine scroll events", afterLock.any { it.vDelta != 0 })
            assertTrue("Locked vertical scroll must suppress later horizontal drift", afterLock.all { it.hDelta == 0 })
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun diagonalTwoFingerScrollStaysFreeForTwoDimensionalPanning() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(enableScrollFling = false),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_DOWN, 400f, 400f, 500f, 400f))
            // Observe phase -> lock SCROLL
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 415f, 415f, 515f, 415f))
            // Start scrolling diagonally past 18dp -> enters FREE 2D mode
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 435f, 435f, 535f, 435f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 460f, 450f, 560f, 450f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 460f, 450f))
            assertTrue("Diagonal scroll should emit positive vertical and negative (natural) horizontal deltas",
                mouse.fineScrolls.any { it.vDelta > 0 } && mouse.fineScrolls.any { it.hDelta < 0 })
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun tapDeadzoneSuppressesMicroJitterDuringClick() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(
                moveThreshold = 20f,
                density = 2f,
                doubleTapMaxIntervalMs = 30,
            ),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            // Small finger roll (< 4dp = 8px) must not drift cursor before click
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_MOVE, 404f, 403f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 404f, 403f))
            delay(50)
            assertTrue("Click micro-jitter should not emit cursor movement", mouse.moves.isEmpty())
            assertEquals(listOf(true), mouse.clicks)
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun pointerAccelerationLowersSlowGainAndBoostsFastFlick() {
        val slow = PointerAcceleration.gain(dxPx = 2f, dyPx = 0f, dtMs = 16L, density = 2f)
        val normal = PointerAcceleration.gain(dxPx = 19.2f, dyPx = 0f, dtMs = 16L, density = 2f)
        val fast = PointerAcceleration.gain(dxPx = 80f, dyPx = 0f, dtMs = 16L, density = 2f)
        assertEquals(0.85f, slow, 0.01f)
        assertEquals(1.00f, normal, 0.01f)
        assertEquals(1.85f, fast, 0.01f)
        assertTrue(slow < normal && normal < fast)
    }

    @Test fun fastTwoFingerScrollFlingsAndStopsImmediatelyOnTouchDown() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(enableScrollFling = true, scrollFlingTickMs = 10, density = 1f),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_DOWN, 400f, 400f, 500f, 400f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 420f, 500f, 420f))
            delay(10)
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 470f, 500f, 470f))
            delay(10)
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 530f, 500f, 530f))
            val beforeLift = mouse.fineScrolls.size
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_UP, 400f, 530f, 500f, 530f, actionIndex = 1))
            delay(45)
            val afterFling = mouse.fineScrolls.size
            assertTrue("Expected scroll fling to emit fine momentum ticks after lift", afterFling > beforeLift)
            // Touching down must brake fling immediately AND consume that tap (no accidental left-click)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            val afterBrake = mouse.fineScrolls.size
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(220)
            assertEquals("ACTION_DOWN must stop scroll fling immediately", afterBrake, mouse.fineScrolls.size)
            assertTrue("Tap that brakes scroll fling must not fire a left-click", mouse.clicks.isEmpty())
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun doubleTapDragInRightEdgeZoneMovesCursorWithoutEmittingScroll() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(
                enableEdgeScrolling = true,
                enableDoubleTapDrag = true,
                doubleTapMaxIntervalMs = 200,
                shortTapMaxMs = 250,
                moveThreshold = 10f,
                density = 1f,
            ),
        )
        try {
            val view = View() // width = 1000 -> right 15% edge zone is x > 850
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 920f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 920f, 400f))
            delay(20)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 920f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_MOVE, 920f, 460f))
            assertTrue(handler.isDragging)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_MOVE, 920f, 500f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 920f, 500f))
            assertTrue("Double-tap drag in edge zone must emit zero scroll", mouse.fineScrolls.isEmpty())
            assertTrue("Double-tap drag in edge zone must move cursor with left button held",
                mouse.moves.any { it.left && it.dy > 0 })
            assertFalse(mouse.moves.last().left)
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun twoFingerLandingDuringPotentialDoubleTapFlushesWithheldFirstClick() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(doubleTapMaxIntervalMs = 200, shortTapMaxMs = 250),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(20)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            // Second finger touches down to two-finger right-click before double-tap resolves
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_DOWN, 400f, 400f, 500f, 400f))
            assertEquals("Withheld first click must flush immediately", listOf(true), mouse.clicks)
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_UP, 400f, 400f, 500f, 400f, actionIndex = 1))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            assertEquals(listOf(true, false), mouse.clicks)
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun microDriftDuringPotentialDoubleTapDoesNotMoveCursorBeforeDoubleClick() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(
                doubleTapMaxIntervalMs = 200,
                shortTapMaxMs = 250,
                moveThreshold = 15f,
                density = 1f,
            ),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(20)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            // Move 6px: larger than 4dp deadzone (4px) but within moveThreshold (15px)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_MOVE, 406f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 406f, 400f))
            assertTrue("Cursor must not drift while double-tap is undecided", mouse.moves.isEmpty())
            assertEquals(listOf(true, true), mouse.clicks)
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun thirdFingerDuringTwoFingerScrollReanchorsWithoutJump() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(enableScrollFling = false, density = 1f),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_DOWN, 400f, 400f, 500f, 400f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 430f, 500f, 430f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 460f, 500f, 460f))
            // Palm/3rd finger touches far away at (100, 100), then lifts without jumping scroll
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_POINTER_DOWN, 2,
                intArrayOf(0, 1, 2), floatArrayOf(400f, 500f, 100f), floatArrayOf(460f, 460f, 100f)))
            val countBeforeLift = mouse.fineScrolls.size
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_POINTER_UP, 2,
                intArrayOf(0, 1, 2), floatArrayOf(400f, 500f, 100f), floatArrayOf(460f, 460f, 100f)))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 470f, 500f, 470f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 470f))
            val afterLift = mouse.fineScrolls.drop(countBeforeLift)
            assertTrue("Scroll after 3rd-finger lift must stay bounded without jump",
                afterLift.all { kotlin.math.abs(it.vDelta) <= 200 && kotlin.math.abs(it.hDelta) <= 50 })
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun accidentalSecondFingerDuringDragKeepsDragAliveUntilDragFingerLifts() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(doubleTapMaxIntervalMs = 200, shortTapMaxMs = 250, moveThreshold = 10f),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(20)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_MOVE, 420f, 400f))
            assertTrue(handler.isDragging)

            // Accidental 2nd finger lands at (700, 700), drags along, and lifts first
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_POINTER_DOWN, 1,
                intArrayOf(0, 1), floatArrayOf(420f, 700f), floatArrayOf(400f, 700f)))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_MOVE, 0,
                intArrayOf(0, 1), floatArrayOf(450f, 700f), floatArrayOf(400f, 700f)))
            assertTrue(handler.isDragging)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_POINTER_UP, 1,
                intArrayOf(0, 1), floatArrayOf(450f, 700f), floatArrayOf(400f, 700f)))
            assertTrue("Lifting non-drag finger must keep drag active", handler.isDragging)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_MOVE, 480f, 400f))
            assertTrue("Drag finger must still move cursor after 2nd finger lifted",
                mouse.moves.any { it.left && it.dx > 0 })
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 480f, 400f))
            assertFalse(handler.isDragging)
            assertFalse(mouse.moves.last().left)
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun verticalAxisLockZeroesOrthogonalFlingVelocity() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(enableScrollFling = true, scrollFlingTickMs = 10, density = 1f),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_DOWN, 400f, 400f, 500f, 400f))
            // Observe phase -> locks SCROLL
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 400f, 410f, 500f, 410f))
            // Pre-lock moves (< 18dp travel) build orthogonal horizontal velocity scrollVelX
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 403f, 418f, 503f, 418f))
            delay(10)
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 407f, 425f, 507f, 425f))
            delay(10)
            // Strong vertical move crosses 18dp -> locks VERTICAL (> 2x ratio) and must zero scrollVelX
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_MOVE, 408f, 455f, 508f, 455f))
            val beforeFling = mouse.fineScrolls.size
            handler.onTouch(view, twoFinger(MotionEvent.ACTION_POINTER_UP, 408f, 455f, 508f, 455f, actionIndex = 1))
            delay(50)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 408f, 455f))
            val flingEvents = mouse.fineScrolls.drop(beforeFling)
            assertTrue("Expected vertical fling momentum", flingEvents.any { it.vDelta != 0 })
            assertTrue("Vertical lock must zero horizontal fling velocity", flingEvents.all { it.hDelta == 0 })
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun secondFingerLandingDuringDoubleTapDragDoesNotEmitGhostRightClickOnRelease() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(
                enableDoubleTapDrag = true,
                enableLongPressRightClick = true,
                doubleTapMaxIntervalMs = 200,
                shortTapMaxMs = 80,
                longPressMinMs = 200,
                moveThreshold = 10f,
            ),
        )
        try {
            val view = View()
            // 1st tap
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(20)
            // 2nd tap held without movement -> enters drag-lock after shortTapMaxMs
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            delay(110)
            assertTrue("Expected drag-lock after holding 2nd tap", handler.isDragging)
            // Accidental 2nd finger lands while dragging; drag finger lifts first, 2nd finger lifts after >longPressMinMs
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_POINTER_DOWN, 1,
                intArrayOf(0, 1), floatArrayOf(400f, 700f), floatArrayOf(400f, 700f)))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_POINTER_UP, 0,
                intArrayOf(0, 1), floatArrayOf(400f, 700f), floatArrayOf(400f, 700f)))
            assertFalse("Drag must end when drag finger lifts", handler.isDragging)
            delay(150)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 0,
                intArrayOf(1), floatArrayOf(700f), floatArrayOf(700f)))
            assertFalse("Lifting accidental 2nd finger after drag must not emit right-click",
                mouse.clicks.contains(false))
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun cancelledOrSlowBoundarySecondTapFlushesWithheldFirstClick() = runBlocking {
        val mouse = RecordingMouse()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(
            mouse, { true }, scope,
            TouchPadGestureHandler.Config(
                enableDoubleTapDrag = true,
                doubleTapMaxIntervalMs = 200,
                shortTapMaxMs = 40,
            ),
        )
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_UP, 400f, 400f))
            delay(15)
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            // Cancel before double-tap resolves -> withheld first click must still fire.
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_CANCEL, 400f, 400f))
            assertEquals("ACTION_CANCEL during potential double-tap must flush first click",
                listOf(true), mouse.clicks)
        } finally {
            handler.reset()
            scope.cancel()
        }
    }
}
