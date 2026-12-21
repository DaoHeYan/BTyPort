package io.github.daoheyan.btyport.receiver.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class SppReceiverProtocolTest {
    @Test
    fun `WELCOME advertises staged text with definite rejection and sixteen KiB limit`() {
        assertArrayEquals(
            byteArrayOf(0x01, 0x00, 0x00, 0xA1.toByte(), 0x40, 0x00),
            SppReceiverProtocol.welcomePayload,
        )
    }
}
