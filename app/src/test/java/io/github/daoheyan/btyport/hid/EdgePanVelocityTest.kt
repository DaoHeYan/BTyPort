package io.github.daoheyan.btyport.hid

import android.view.MotionEvent
import android.view.View
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgePanVelocityTest {
    private fun speed(position: Float, extent: Int = 1000) =
        EdgePanVelocity.axis(position, extent, 0.08f, 18)

    @Test fun oppositeEdgesHaveSymmetricSignedSpeeds() {
        assertEquals(-9, speed(40f))
        assertEquals(9, speed(960f))
        // Same policy on the vertical axis, with a different height.
        assertEquals(-9, speed(20f, 500))
        assertEquals(9, speed(480f, 500))
    }

    @Test fun centerAndZoneBoundariesStopMovement() {
        for (position in listOf(80f, 500f, 920f)) assertEquals(0, speed(position))
    }

    @Test fun OutsideCoordinatesCannotExceedSpeedBudget() {
        assertEquals(-18, speed(-200f))
        assertEquals(18, speed(1200f))
    }

    @Test fun unusableGeometryOrDisabledSpeedDoesNotMove() {
        assertEquals(0, speed(0f, 0))
        assertEquals(0, EdgePanVelocity.axis(0f, 1000, 0f, 18))
        assertEquals(0, EdgePanVelocity.axis(0f, 1000, 0.08f, 0))
    }

    private fun checkLoopStops(invalidateOwner: Boolean) = runBlocking {
        var current = true
        val moves = mutableListOf<Pair<Int, Int>>()
        val mouse = object : MouseSink {
            override fun isCurrent() = current
            override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
                moves += dx to dy
            }
            override fun click(left: Boolean) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val handler = TouchPadGestureHandler(mouse, { true }, scope,
            TouchPadGestureHandler.Config(edgeAutoPanTickMs = 10))
        try {
            val view = View()
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_DOWN, 400f, 400f))
            handler.isDragging = true
            handler.onTouch(view, MotionEvent(MotionEvent.ACTION_MOVE, 40f, 40f))
            assertTrue(moves.contains(-9 to -9))
            if (invalidateOwner) current = false else handler.reset()
            val count = moves.size
            delay(40)
            assertEquals(count, moves.size)
        } finally {
            handler.reset()
            scope.cancel()
        }
    }

    @Test fun resetStopsEdgePanLoop() = checkLoopStops(false)
    @Test fun expiredOwnerStopsEdgePanLoop() = checkLoopStops(true)
}
