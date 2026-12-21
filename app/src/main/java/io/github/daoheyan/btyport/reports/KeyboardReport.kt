package io.github.daoheyan.btyport.reports

import io.github.daoheyan.btyport.DescriptorCollection
import kotlin.experimental.and
import kotlin.experimental.or

class KeyboardReport(
    val bytes: ByteArray = ByteArray(8) { 0 }
) {

    var leftControl: Boolean
        get() = (bytes[0] and 0b00000001.toByte()) != 0.toByte()
        set(value) {
            bytes[0] = if (value) bytes[0] or 0b00000001.toByte() else bytes[0] and 0b11111110.toByte()
        }

    var leftShift: Boolean
        get() = (bytes[0] and 0b00000010.toByte()) != 0.toByte()
        set(value) {
            bytes[0] = if (value) bytes[0] or 0b00000010.toByte() else bytes[0] and 0b11111101.toByte()
        }

    var leftAlt: Boolean
        get() = (bytes[0] and 0b00000100.toByte()) != 0.toByte()
        set(value) {
            bytes[0] = if (value) bytes[0] or 0b00000100.toByte() else bytes[0] and 0b11111011.toByte()
        }

    var leftGui: Boolean
        get() = (bytes[0] and 0b00001000.toByte()) != 0.toByte()
        set(value) {
            bytes[0] = if (value) bytes[0] or 0b00001000.toByte() else bytes[0] and 0b11110111.toByte()
        }

    var rightControl: Boolean
        get() = (bytes[0] and 0b00010000.toByte()) != 0.toByte()
        set(value) {
            bytes[0] = if (value) bytes[0] or 0b00010000.toByte() else bytes[0] and 0b11101111.toByte()
        }

    var rightShift: Boolean
        get() = (bytes[0] and 0b00100000.toByte()) != 0.toByte()
        set(value) {
            bytes[0] = if (value) bytes[0] or 0b00100000.toByte() else bytes[0] and 0b11011111.toByte()
        }

    var rightAlt: Boolean
        get() = (bytes[0] and 0b01000000.toByte()) != 0.toByte()
        set(value) {
            bytes[0] = if (value) bytes[0] or 0b01000000.toByte() else bytes[0] and 0b10111111.toByte()
        }

    var rightGui: Boolean
        get() = (bytes[0].toInt() and 0b10000000) != 0
        set(value) {
            bytes[0] = if (value) (bytes[0] or 0b10000000.toByte()) else (bytes[0] and 0b01111111.toByte())
        }

    fun reset() {
        bytes.fill(0)
    }

    fun setKey(key: Byte, modifiers: Byte = 0) {
        reset()
        bytes[0] = modifiers
        bytes[2] = key
    }

    /**
     * 新增按鍵到當前報告 (支援多鍵同時按下)
     * HID 緩衝區從 index 2 到 7 可以放最多 6 個按鍵
     */
    fun addKey(keyCode: Byte) {
        for (i in 2..7) {
            if (bytes[i] == 0.toByte()) {
                bytes[i] = keyCode
                break
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KeyboardReport) return false
        return bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        return bytes.contentHashCode()
    }

    companion object {
        val ID = DescriptorCollection.KEYBOARD_ID.toInt() and 0xFF
    }
}