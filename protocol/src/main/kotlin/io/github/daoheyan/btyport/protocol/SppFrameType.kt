package io.github.daoheyan.btyport.protocol

object SppFrameType {
    /** Retired v1 text, below the protocol baseline; peers reject it. Never reuse 0x01. */
    const val TEXT: Byte = 0x01
    const val TOUCH: Byte = 0x02
    const val CONTROL: Byte = 0x03
    /** Reserved wire value; no current peer sends it. Keep it so 0x04 is never reused. */
    const val RESPONSE: Byte = 0x04
    const val PING: Byte = 0x05
    const val PONG: Byte = 0x06
    const val HELLO: Byte = 0x07
    const val WELCOME: Byte = 0x08
    const val TEXT_BEGIN: Byte = 0x09
    const val TEXT_CHUNK: Byte = 0x0A
    const val TEXT_COMMIT: Byte = 0x0B
    const val TEXT_RESULT: Byte = 0x0C
    // 0x0D / 0x0E (HID_WATCH / HID_WATCH_RESULT) are retired; never reuse them.
    /** Explicit SPP editing-key request (`0x0F`), enabled when WELCOME advertises `editKeys`. */
    const val KEY_ACTION: Byte = 0x0F
    const val KEY_ACTION_RESULT: Byte = 0x10
}
