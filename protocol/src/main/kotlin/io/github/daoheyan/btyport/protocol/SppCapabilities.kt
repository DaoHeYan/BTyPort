package io.github.daoheyan.btyport.protocol

class SppCapabilities(val bitmap: Short) {
    fun supportsTouch(payload: ByteArray): Boolean {
        if (!touchInject || payload.size < 5) return false
        val count = payload[4].toInt() and 0xff
        if (payload.size != 5 + count * 7) return false
        repeat(count) { index ->
            val offset = 5 + index * 7
            when (payload[offset + 1].toInt() and 0xff) {
                in 0..3, 5 -> Unit
                4 -> if (payload[offset + 6] != 0.toByte() && !scroll) return false
                6 -> if (!scroll) return false
                7 -> if (!fineScroll) return false
                in 8..10 -> if (!pinchZoom) return false
                else -> return false
            }
        }
        return true
    }

    /** Text (bit 0) and staged text (bit 5) are mandatory; peers without them are rejected. */
    val meetsBaseline: Boolean get() = has(0) && has(5)

    // The remaining bits describe what the receiving host can do, not protocol versions.
    val touchInject: Boolean get() = has(1)
    val scroll: Boolean get() = has(2)
    val pinchZoom: Boolean get() = has(3)
    val heartbeatDuringText: Boolean get() = has(6)
    val definiteTextRejection: Boolean get() = has(7)
    val mediaControl: Boolean get() = has(8)
    // Bits 4, 9, and 10 are retired and must never be reused.
    val editKeys: Boolean get() = has(11)
    val fineScroll: Boolean get() = has(12)

    private fun has(bit: Int) = (bitmap.toInt() and (1 shl bit)) != 0
}
