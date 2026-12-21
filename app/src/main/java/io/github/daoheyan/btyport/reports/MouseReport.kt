package io.github.daoheyan.btyport.reports

import io.github.daoheyan.btyport.DescriptorCollection
import kotlin.experimental.and
import kotlin.experimental.or

// 配合 DescriptorCollection 的定義：
// Byte 0: 按鍵 (Bit 0: 左鍵, Bit 1: 右鍵)
// Byte 1: X 軸
// Byte 2: Y 軸
// Byte 3: 滾輪
class MouseReport(val bytes: ByteArray = ByteArray(4) { 0 }) {

    var leftButton: Boolean
        get() = (bytes[0].toInt() and 1) != 0
        set(value) {
            if (value) bytes[0] = (bytes[0] or 1.toByte())
            else bytes[0] = (bytes[0] and 0xFE.toByte())
        }

    var rightButton: Boolean
        get() = (bytes[0].toInt() and 2) != 0
        set(value) {
            if (value) bytes[0] = (bytes[0] or 2.toByte())
            else bytes[0] = (bytes[0] and 0xFD.toByte())
        }

    var dx: Byte
        get() = bytes[1]
        set(value) { bytes[1] = value }

    var dy: Byte
        get() = bytes[2]
        set(value) { bytes[2] = value }

    var wheel: Byte
        get() = bytes[3]
        set(value) { bytes[3] = value }

    fun reset() = bytes.fill(0)

    companion object {
        val ID = DescriptorCollection.MOUSE_ID.toInt() and 0xFF
    }
}