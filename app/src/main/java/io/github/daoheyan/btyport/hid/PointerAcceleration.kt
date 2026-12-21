package io.github.daoheyan.btyport.hid

import kotlin.math.hypot

/**
 * Pure pointer acceleration curve for single-finger touchpad movement.
 * Keeps normal drawing/pointing speeds in a flat 1.0x plateau so circular motions
 * feel linear and predictable, eases slightly at very slow speeds for fine aiming,
 * and smoothly boosts only on genuine fast flicks.
 */
internal object PointerAcceleration {
    private const val MIN_DT_MS = 6L
    private const val MAX_DT_MS = 40L

    private const val SLOW_SPEED_DP_PER_MS = 0.12f
    private const val PLATEAU_START_DP_PER_MS = 0.25f
    private const val PLATEAU_END_DP_PER_MS = 0.85f
    private const val FAST_SPEED_DP_PER_MS = 2.20f

    private const val MIN_GAIN = 0.85f
    private const val NORMAL_GAIN = 1.00f
    private const val MAX_GAIN = 1.85f

    fun speedDpPerMs(dxPx: Float, dyPx: Float, dtMs: Long, density: Float): Float {
        if (dxPx == 0f && dyPx == 0f) return 0f
        val safeDensity = if (density > 0f) density else 1f
        val clampedDt = dtMs.coerceIn(MIN_DT_MS, MAX_DT_MS).toFloat()
        return hypot(dxPx.toDouble(), dyPx.toDouble()).toFloat() / safeDensity / clampedDt
    }

    fun gainForSpeed(speedDpPerMs: Float): Float = when {
        speedDpPerMs <= SLOW_SPEED_DP_PER_MS -> MIN_GAIN
        speedDpPerMs <= PLATEAU_START_DP_PER_MS -> {
            val t = (speedDpPerMs - SLOW_SPEED_DP_PER_MS) / (PLATEAU_START_DP_PER_MS - SLOW_SPEED_DP_PER_MS)
            MIN_GAIN + t * (NORMAL_GAIN - MIN_GAIN)
        }
        speedDpPerMs <= PLATEAU_END_DP_PER_MS -> NORMAL_GAIN
        speedDpPerMs <= FAST_SPEED_DP_PER_MS -> {
            val t = (speedDpPerMs - PLATEAU_END_DP_PER_MS) / (FAST_SPEED_DP_PER_MS - PLATEAU_END_DP_PER_MS)
            NORMAL_GAIN + t * (MAX_GAIN - NORMAL_GAIN)
        }
        else -> MAX_GAIN
    }

    fun gain(dxPx: Float, dyPx: Float, dtMs: Long, density: Float): Float {
        if (dxPx == 0f && dyPx == 0f) return NORMAL_GAIN
        return gainForSpeed(speedDpPerMs(dxPx, dyPx, dtMs, density))
    }
}
