package io.github.daoheyan.btyport.hid

/** Signed displacement per tick; the gesture owner and timer remain in the handler. */
internal object EdgePanVelocity {
    fun axis(position: Float, extent: Int, zoneRatio: Float, maxSpeed: Int): Int {
        if (extent <= 0 || zoneRatio <= 0f || maxSpeed <= 0) return 0
        val zone = extent * zoneRatio
        return when {
            position < zone -> -((zone - position) / zone * maxSpeed).toInt().coerceIn(0, maxSpeed)
            position > extent - zone -> ((position - (extent - zone)) / zone * maxSpeed).toInt().coerceIn(0, maxSpeed)
            else -> 0
        }
    }
}
