package io.github.daoheyan.btyport.reports

import io.github.daoheyan.btyport.DescriptorCollection

/**
 * Consumer Report (Report ID: 3) — 16-bit Array
 * 2 bytes，寫入 16-bit 的 Usage ID (Little Endian)。
 * 這種格式在舊版 Android (如 Android 7) 上的相容性遠高於 Bit-mapped。
 */
class ConsumerReport(
    val bytes: ByteArray = ByteArray(2) { 0 }
) {
    /** 送出指定的 usage（按下） */
    fun press(usage: Int) {
        bytes[0] = (usage and 0xFF).toByte()
        bytes[1] = ((usage shr 8) and 0xFF).toByte()
    }

    /** A single-usage array belongs to the latest press; an older UP cannot release it. */
    fun release(usage: Int): Boolean {
        val current = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
        if (current == 0 || current != usage) return false
        reset()
        return true
    }

    fun reset() {
        bytes[0] = 0
        bytes[1] = 0
    }

    companion object {
        val ID = DescriptorCollection.CONSUMER_ID.toInt() and 0xFF

        // descriptor 中對應的 Consumer Usage IDs
        const val VOLUME_UP   = 0x00E9
        const val VOLUME_DOWN = 0x00EA
        const val MUTE        = 0x00E2
        const val PLAY_PAUSE  = 0x00CD
        const val SLEEP       = 0x0032
        const val PREV        = 0x00B6
        const val HOME        = 0x0223
        const val BACK        = 0x0224

        // 改回標準的 POWER Usage ID (0x30)，配合 Array 格式使用
        const val POWER       = 0x0030
    }
}
