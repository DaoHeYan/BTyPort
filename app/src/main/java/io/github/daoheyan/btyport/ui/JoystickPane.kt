package io.github.daoheyan.btyport.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RelativeLayout
import androidx.core.content.ContextCompat
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.hid.HidKeyboardSender
import io.github.daoheyan.btyport.hid.MouseSink

class JoystickPane(
    private val context: Context,
    private val hidKeyboard: HidKeyboardSender,
    private val mouse: MouseSink,
    private val isPointerAvailable: () -> Boolean = { true },
    private val onNavigation: () -> Unit = {},
) {
    private val handler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null
    private var joystickView: JoystickView? = null
    private var tickScheduled = false
    private var trackPointMode = false
    private var uiActive = true
    private var pointerMouse: MouseSink? = null
    private var toggleButton: Button? = null
    private var directionOwner: ((() -> Unit) -> Boolean)? = null

    private fun stopTicks() {
        tickRunnable?.let(handler::removeCallbacks)
        tickScheduled = false
        pointerMouse = null
    }

    private fun startTicksIfNeeded() {
        val joystick = joystickView ?: return
        val runnable = tickRunnable ?: return
        if (!uiActive || !trackPointMode || (joystick.offsetX == 0f && joystick.offsetY == 0f)) {
            stopTicks()
            return
        }
        if (!isPointerAvailable()) { resetInteraction(); return }
        if (pointerMouse == null) pointerMouse = mouse.captureSession()
        if (pointerMouse?.isCurrent() != true) { resetInteraction(); return }
        if (!tickScheduled) {
            tickScheduled = true
            handler.post(runnable)
        }
    }

    fun install(container: ViewGroup) {
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density

        val layered = RelativeLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (160 * dp).toInt()
            )
        }

        val joystick = JoystickView(context).apply {
            id = View.generateViewId()
            layoutParams = RelativeLayout.LayoutParams((160 * dp).toInt(), (160 * dp).toInt()).apply {
                addRule(RelativeLayout.CENTER_IN_PARENT)
            }
            onStateChangeListener = { state ->
                if (!trackPointMode) {
                    val pressed = state.up || state.down || state.left || state.right
                    val accepted = directionOwner ?: if (pressed) hidKeyboard.captureGesture().also { directionOwner = it } else null
                    accepted?.invoke {
                        if (pressed) onNavigation()
                        hidKeyboard.sendJoystick(state.up, state.down, state.left, state.right)
                    }
                    if (!pressed) directionOwner = null
                }
            }
            onOffsetChangeListener = { x, y ->
                if (trackPointMode && (x != 0f || y != 0f)) startTicksIfNeeded() else stopTicks()
            }
        }
        joystickView = joystick

        tickRunnable = object : Runnable {
            override fun run() {
                tickScheduled = false
                if (!uiActive || !trackPointMode || (joystick.offsetX == 0f && joystick.offsetY == 0f)) return
                val accepted = pointerMouse
                if (!isPointerAvailable() || accepted?.isCurrent() != true) { resetInteraction(); return }
                val speedX = (joystick.offsetX * 12).toInt()
                val speedY = (joystick.offsetY * 12).toInt()
                if (speedX != 0 || speedY != 0) {
                    accepted.update(speedX, speedY, false, false, 0)
                }
                tickScheduled = true
                handler.postDelayed(this, 16)
            }
        }

        val toggle = Button(context).apply {
            setText(R.string.joystick_direction_keys)
            textSize = 9f
            setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
            setTextColor(ContextCompat.getColor(context, R.color.ui_text_secondary))
            setBackgroundResource(R.drawable.btn_toggle_border)
            stateListAnimator = null

            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.WRAP_CONTENT,
                (48 * dp).toInt()
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                addRule(RelativeLayout.ALIGN_PARENT_END)
                setMargins(0, 0, (12 * dp).toInt(), (12 * dp).toInt())
            }

            setOnClickListener {
                if (!isPointerAvailable()) { refreshAvailability(); return@setOnClickListener }
                joystick.resetInteraction()
                trackPointMode = !trackPointMode
                if (trackPointMode) {
                    setText(R.string.joystick_pointer)
                    setTextColor(ContextCompat.getColor(context, R.color.ui_accent))
                    joystick.stickColor = ContextCompat.getColor(context, R.color.ui_accent)
                } else {
                    setText(R.string.joystick_direction_keys)
                    setTextColor(ContextCompat.getColor(context, R.color.ui_text_secondary))
                    joystick.stickColor = ContextCompat.getColor(context, R.color.ui_joystick_thumb)
                    stopTicks()
                }
                joystick.invalidate()
            }
        }
        toggleButton = toggle

        layered.addView(joystick)
        layered.addView(toggle)
        container.addView(layered)
        refreshAvailability()
    }

    fun resetInteraction() {
        stopTicks()
        joystickView?.resetInteraction()
        directionOwner = null
    }

    fun refreshAvailability() {
        val available = isPointerAvailable()
        if (!available && trackPointMode) {
            resetInteraction()
            trackPointMode = false
            joystickView?.stickColor = ContextCompat.getColor(context, R.color.ui_joystick_thumb)
            joystickView?.invalidate()
        }
        toggleButton?.apply {
            isEnabled = available
            alpha = if (available) 1f else 0.55f
            setText(when {
                !available -> R.string.joystick_pointer_unavailable
                trackPointMode -> R.string.joystick_pointer
                else -> R.string.joystick_direction_keys
            })
            setTextColor(ContextCompat.getColor(context, if (trackPointMode) R.color.ui_accent else R.color.ui_text_secondary))
            tooltipText = if (available) null else context.getString(R.string.joystick_pointer_requires_mouse)
            contentDescription = if (available) text else tooltipText
        }
    }

    fun setUiActive(active: Boolean) {
        uiActive = active
        if (active) {
            startTicksIfNeeded()
        } else {
            stopTicks()
            joystickView?.resetInteraction()
            directionOwner = null
        }
    }

    fun dispose() {
        stopTicks()
        joystickView?.resetInteraction()
        joystickView = null
        tickRunnable = null
        toggleButton = null
    }
}
