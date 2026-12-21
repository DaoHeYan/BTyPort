package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.spp.SppDeliveryResult

/** Serial IME output. SPP returns only after the peer has processed the preceding text. */
internal class TextInputDispatcher(
    private val useSpp: Boolean,
    private val sendSpp: suspend (String) -> SppDeliveryResult,
    private val sendHid: suspend (String) -> Boolean,
    private val tapHid: suspend (Byte) -> Boolean,
    private val sendSppEditKey: (suspend (Byte, Int) -> SppDeliveryResult)? = null,
    private val canEncodeHid: (String) -> Boolean = { true },
) {
    suspend fun sendText(text: String): SppDeliveryResult {
        val parts = text.split('\n')
        if (!useSpp && parts.any { it.isNotEmpty() && !canEncodeHid(it) }) {
            return SppDeliveryResult.UNSUPPORTED_ENCODING
        }
        for ((i, part) in parts.withIndex()) {
            // A failed segment stops this command before any later newline or text.
            // TextInputBridge invalidates the failed InputConnection's queued commands.
            if (part.isNotEmpty()) {
                val r = dispatch(part)
                if (r != SppDeliveryResult.DELIVERED) return r
            }
            if (i < parts.lastIndex) {
                val r = sendEnter()
                if (r != SppDeliveryResult.DELIVERED) return r
            }
        }
        return SppDeliveryResult.DELIVERED
    }

    suspend fun sendEnter(): SppDeliveryResult {
        val editKey = sendSppEditKey
        if (useSpp && editKey != null) return editKey(SppProtocol.KEY_ACTION_ENTER, 1)
        return if (tapHid(0x28)) SppDeliveryResult.DELIVERED else SppDeliveryResult.FAILED
    }

    suspend fun sendBackspaces(count: Int): SppDeliveryResult {
        val editKey = sendSppEditKey
        if (useSpp && editKey != null) return editKey(SppProtocol.KEY_ACTION_BACKSPACE, count)
        repeat(count) { if (!tapHid(0x2a)) return SppDeliveryResult.FAILED }
        return SppDeliveryResult.DELIVERED
    }

    private suspend fun dispatch(text: String): SppDeliveryResult {
        // SPP is character input even for Gboard's single-character ASCII deltas.
        // A HID shortcut here changes the text under the host's IME/layout/CapsLock.
        // Receipt completion still orders later deletion, Enter and replacement text.
        if (useSpp) return sendSpp(text)
        return if (sendHid(text)) SppDeliveryResult.DELIVERED else SppDeliveryResult.FAILED
    }
}
