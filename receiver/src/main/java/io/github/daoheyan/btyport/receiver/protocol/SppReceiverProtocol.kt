package io.github.daoheyan.btyport.receiver.protocol

import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppProtocol

internal object SppReceiverProtocol {
    /**
     * Bit 0 (text), bit 5 (staged text), and bit 7 (definite rejection).
     * Android often refuses input before applying it (password field, locked screen, no editor),
     * and status 1 keeps the connection for the next field instead of closing it like Linux.
     * `KEY_ACTION` (`0x0F`) handling is implemented and tested, while bit 11 (`editKeys`) is
     * withheld from WELCOME until verified on real receiver hardware.
     */
    const val CAPABILITIES: Int = 0x00A1
    const val CAP_EDIT_KEYS: Int = 0x0800

    val welcomePayload: ByteArray
        get() = welcomePayload(CAPABILITIES)

    fun welcomePayload(capabilities: Int): ByteArray =
        SppProtocol.welcomePayload(capabilities, SppFrame.MAX_PAYLOAD_SIZE)
}
