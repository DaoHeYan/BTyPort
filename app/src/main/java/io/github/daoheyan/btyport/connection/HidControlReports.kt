package io.github.daoheyan.btyport.connection

import io.github.daoheyan.btyport.DescriptorCollection

/** Control-channel state only. Input snapshots are owned by senders, so reject unsupported reads. */
internal class HidControlReports {
    sealed interface Reply {
        data class Data(val bytes: ByteArray) : Reply
        data class Error(val code: Byte) : Reply
    }
    var inputMode: Byte = 0
        private set
    private var leds: Byte = 0

    fun get(ptp: Boolean, type: Byte, id: Byte, size: Int): Reply {
        val value = when {
            !ptp && type == OUTPUT && id == KEYBOARD_ID -> leds
            ptp && type == FEATURE && id == DescriptorCollection.FEATURE_CONTACT_MAX_ID -> DescriptorCollection.PTP_CONTACT_COUNT.toByte()
            ptp && type == FEATURE && id == DescriptorCollection.FEATURE_INPUT_MODE_ID -> inputMode
            type == INPUT -> return Reply.Error(UNSUPPORTED)
            else -> return Reply.Error(INVALID_ID)
        }
        if (size < 0) return Reply.Error(INVALID_PARAMETER)
        return Reply.Data(byteArrayOf(value))
    }

    fun set(ptp: Boolean, type: Byte, id: Byte, data: ByteArray?): Byte {
        val mode = ptp && type == FEATURE && id == DescriptorCollection.FEATURE_INPUT_MODE_ID
        val keyboardLeds = !ptp && type == OUTPUT && id == KEYBOARD_ID
        if (!mode && !keyboardLeds) return INVALID_ID
        if (data == null || data.size != 1) return INVALID_PARAMETER
        val value = data[0].toInt() and 0xff
        if ((mode && value > 10) || (keyboardLeds && value > 31)) return INVALID_PARAMETER
        if (mode) inputMode = data[0] else leds = data[0]
        return SUCCESS
    }

    companion object {
        private const val INPUT: Byte = 1
        private const val OUTPUT: Byte = 2
        private const val FEATURE: Byte = 3
        private const val KEYBOARD_ID: Byte = 8
        const val SUCCESS: Byte = 0
        const val INVALID_ID: Byte = 2
        const val UNSUPPORTED: Byte = 3
        const val INVALID_PARAMETER: Byte = 4
    }
}
