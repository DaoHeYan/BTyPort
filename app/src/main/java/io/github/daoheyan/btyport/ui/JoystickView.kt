package io.github.daoheyan.btyport.ui
import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import io.github.daoheyan.btyport.R
import kotlin.math.*

class JoystickView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var centerX = 0f
    private var centerY = 0f
    private var baseRadius = 0f
    private var hatRadius = 0f
    
    private var hatX = 0f
    private var hatY = 0f

    private var isGrabbed = false
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    data class StickState(
        val up: Boolean = false,
        val down: Boolean = false,
        val left: Boolean = false,
        val right: Boolean = false
    )
    private var currentState = StickState()

    var offsetX = 0f
    var offsetY = 0f

    var onStateChangeListener: ((StickState) -> Unit)? = null
    var onOffsetChangeListener: ((Float, Float) -> Unit)? = null

    var stickColor = ContextCompat.getColor(context, R.color.ui_joystick_thumb)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        centerX = w / 2f
        centerY = h / 2f
        baseRadius = min(w, h) / 2f * 0.85f
        hatRadius = baseRadius * 0.45f
        hatX = centerX
        hatY = centerY
    }

    override fun onDraw(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.color = ContextCompat.getColor(context, R.color.ui_joystick_base)
        canvas.drawCircle(centerX, centerY, baseRadius, paint)

        paint.style = Paint.Style.FILL
        paint.color = stickColor
        canvas.drawCircle(hatX, hatY, hatRadius, paint)

        paint.color = "#FFFFFF".toColorInt()
        paint.alpha = 40
        canvas.drawCircle(hatX - hatRadius * 0.2f, hatY - hatRadius * 0.2f, hatRadius * 0.4f, paint)
        paint.alpha = 255
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val dx = event.x - centerX
                val dy = event.y - centerY
                val dist = sqrt(dx * dx + dy * dy)
                if (dist < hatRadius * 1.5f) {
                    isGrabbed = true
                    activePointerId = event.getPointerId(0)
                    moveJoystick(event.x, event.y)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (isGrabbed) {
                    val pointerIndex = event.findPointerIndex(activePointerId)
                    if (pointerIndex >= 0) {
                        moveJoystick(event.getX(pointerIndex), event.getY(pointerIndex))
                    } else {
                        finishGesture(announceClick = false)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (isGrabbed && event.getPointerId(event.actionIndex) == activePointerId) {
                    finishGesture(announceClick = true)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (isGrabbed && event.getPointerId(event.actionIndex) == activePointerId) {
                    finishGesture(announceClick = true)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                finishGesture(announceClick = false)
            }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        finishGesture(announceClick = false)
        super.onDetachedFromWindow()
    }

    fun resetInteraction() {
        finishGesture(announceClick = false)
    }

    private fun finishGesture(announceClick: Boolean) {
        if (announceClick && isGrabbed) performClick()
        isGrabbed = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        resetJoystick()
    }

    private fun moveJoystick(targetX: Float, targetY: Float) {
        val dx = targetX - centerX
        val dy = targetY - centerY
        val dist = sqrt(dx * dx + dy * dy)

        if (baseRadius <= 0f) return

        val inputScale = if (dist > baseRadius) baseRadius / dist else 1f
        val inputX = dx * inputScale
        val inputY = dy * inputScale
        offsetX = inputX / baseRadius
        offsetY = inputY / baseRadius

        // Keep the entire thumb inside the view, including an antialiasing margin.
        // Only constrain its drawing; cursor speed and direction thresholds use the original travel.
        val drawingRadius = (min(width, height) / 2f - hatRadius - 1f).coerceAtLeast(0f)
        val drawingScale = if (dist > drawingRadius) drawingRadius / dist else 1f
        hatX = centerX + dx * drawingScale
        hatY = centerY + dy * drawingScale
        
        onOffsetChangeListener?.invoke(offsetX, offsetY)
        updateDiscreteState(inputX, inputY)
        invalidate()
    }

    private fun resetJoystick() {
        offsetX = 0f; offsetY = 0f
        onOffsetChangeListener?.invoke(0f, 0f)
        if (currentState != StickState()) {
            currentState = StickState()
            onStateChangeListener?.invoke(currentState)
        }
        hatX = centerX; hatY = centerY
        invalidate()
    }

    private fun updateDiscreteState(dx: Float, dy: Float) {
        val dist = sqrt(dx * dx + dy * dy)
        val threshold = baseRadius * 0.35f
        
        val newState = if (dist < threshold) {
            StickState()
        } else {
            val angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            // 對角線判定角度縮小至 20 度
            when {
                angle in -55.0..-35.0 -> StickState(up = true, right = true)
                angle in -125.0..-55.0 -> StickState(up = true)
                angle in -145.0..-125.0 -> StickState(up = true, left = true)
                angle > 145.0 || angle < -145.0 -> StickState(left = true)
                angle in 125.0..145.0 -> StickState(down = true, left = true)
                angle in 55.0..125.0 -> StickState(down = true)
                angle in 35.0..55.0 -> StickState(down = true, right = true)
                else -> StickState(right = true)
            }
        }
        if (newState != currentState) {
            currentState = newState
            onStateChangeListener?.invoke(currentState)
        }
    }
}
