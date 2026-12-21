package io.github.daoheyan.btyport.ui
import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.withRotation
import io.github.daoheyan.btyport.R
import kotlin.math.*

class RemoteDpadView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var centerX = 0f
    private var centerY = 0f
    private var outerRadius = 0f
    private var innerRadius = 0f

    enum class Direction { NONE, UP, DOWN, LEFT, RIGHT, CENTER }
    private var pressedDirection = Direction.NONE
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    var onDirectionListener: ((Direction, Boolean) -> Unit)? = null

    // 顏色設定
    private val colorNormal = ContextCompat.getColor(context, R.color.ui_remote_panel)
    private val colorPressed = ContextCompat.getColor(context, R.color.ui_accent)
    private val colorArrow = ContextCompat.getColor(context, R.color.white)
    private val colorCenter = ContextCompat.getColor(context, R.color.ui_remote_pad)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        centerX = w / 2f
        centerY = h / 2f
        outerRadius = min(w, h) / 2f * 0.95f
        innerRadius = outerRadius * 0.48f
    }

    override fun onDraw(canvas: Canvas) {
        // 1. 畫背景圓 (外圈)
        paint.style = Paint.Style.FILL
        
        // 分別畫四個扇形以顯示不同按壓狀態
        drawSegment(canvas, Direction.UP, -135f, 90f)
        drawSegment(canvas, Direction.RIGHT, -45f, 90f)
        drawSegment(canvas, Direction.DOWN, 45f, 90f)
        drawSegment(canvas, Direction.LEFT, 135f, 90f)

        // 2. 畫中間圓 (OK 鍵)
        paint.color = if (pressedDirection == Direction.CENTER) colorPressed else colorCenter
        canvas.drawCircle(centerX, centerY, innerRadius, paint)
        
        // 3. 畫箭頭
        drawArrows(canvas)
    }

    private fun drawSegment(canvas: Canvas, dir: Direction, startAngle: Float, sweepAngle: Float) {
        paint.color = if (pressedDirection == dir) colorPressed else colorNormal
        val rectF = RectF(centerX - outerRadius, centerY - outerRadius, centerX + outerRadius, centerY + outerRadius)
        
        path.reset()
        path.arcTo(rectF, startAngle, sweepAngle)
        path.lineTo(centerX, centerY)
        path.close()
        
        canvas.drawPath(path, paint)
    }

    private fun drawArrows(canvas: Canvas) {
        paint.color = colorArrow
        paint.strokeWidth = 6f
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        
        val arrowOffset = (outerRadius + innerRadius) / 2f
        val arrowSize = 15f

        // 上箭頭
        drawArrowIcon(canvas, centerX, centerY - arrowOffset, 0f, arrowSize)
        // 下箭頭
        drawArrowIcon(canvas, centerX, centerY + arrowOffset, 180f, arrowSize)
        // 左箭頭
        drawArrowIcon(canvas, centerX - arrowOffset, centerY, -90f, arrowSize)
        // 右箭頭
        drawArrowIcon(canvas, centerX + arrowOffset, centerY, 90f, arrowSize)
        
        // 中間 OK 文字
        paint.style = Paint.Style.FILL
        paint.textSize = innerRadius * 0.5f
        paint.textAlign = Paint.Align.CENTER
        paint.isFakeBoldText = true
        val fontMetrics = paint.fontMetrics
        val textY = centerY - (fontMetrics.ascent + fontMetrics.descent) / 2f
        canvas.drawText("OK", centerX, textY, paint)
    }

    private fun drawArrowIcon(canvas: Canvas, x: Float, y: Float, rotation: Float, size: Float) {
        canvas.withRotation(rotation, x, y) {
            path.reset()
            path.moveTo(x - size, y + size / 2)
            path.lineTo(x, y - size / 2)
            path.lineTo(x + size, y + size / 2)
            drawPath(path, paint)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                updateDirection(event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> {
                val pointerIndex = event.findPointerIndex(activePointerId)
                if (pointerIndex >= 0) {
                    updateDirection(event.getX(pointerIndex), event.getY(pointerIndex))
                } else {
                    finishGesture(announceClick = false)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == activePointerId) {
                    finishGesture(announceClick = true)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (event.getPointerId(event.actionIndex) == activePointerId) {
                    finishGesture(announceClick = true)
                }
            }
            MotionEvent.ACTION_CANCEL -> finishGesture(announceClick = false)
        }
        return true
    }

    override fun onDetachedFromWindow() {
        finishGesture(announceClick = false)
        super.onDetachedFromWindow()
    }

    fun resetInteraction() = finishGesture(announceClick = false)

    private fun updateDirection(x: Float, y: Float) {
        val tx = x - centerX
        val ty = y - centerY
        val distance = sqrt(tx * tx + ty * ty)
        val oldDir = pressedDirection
        pressedDirection = when {
            distance < innerRadius -> Direction.CENTER
            distance < outerRadius -> {
                val angle = Math.toDegrees(atan2(ty.toDouble(), tx.toDouble())).toFloat()
                when {
                    angle in -135.0..-45.0 -> Direction.UP
                    angle in -45.0..45.0 -> Direction.RIGHT
                    angle in 45.0..135.0 -> Direction.DOWN
                    else -> Direction.LEFT
                }
            }
            else -> Direction.NONE
        }
        if (oldDir != pressedDirection) {
            if (oldDir != Direction.NONE) onDirectionListener?.invoke(oldDir, false)
            if (pressedDirection != Direction.NONE) onDirectionListener?.invoke(pressedDirection, true)
            invalidate()
        }
    }

    private fun finishGesture(announceClick: Boolean) {
        val hadDirection = pressedDirection != Direction.NONE
        val hadPointer = activePointerId != MotionEvent.INVALID_POINTER_ID
        if (hadDirection) onDirectionListener?.invoke(pressedDirection, false)
        if (announceClick && hadDirection) performClick()
        pressedDirection = Direction.NONE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        if (hadDirection || hadPointer) invalidate()
    }
}
