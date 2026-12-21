package io.github.daoheyan.btyport.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

class SppFrameTest {
    @Test
    fun `encoder matches golden wire bytes`() {
        assertArrayEquals(
            bytes(0xAA, 0x07, 0x00, 0x03, 0x01, 0x00, 0x00, 0x01),
            SppFrame(SppFrameType.HELLO, bytes(0x01, 0x00, 0x00)).toBytes(),
        )
        assertArrayEquals(
            bytes(0xAA, 0x08, 0x00, 0x06, 0x01, 0x00, 0x00, 0x01, 0x40, 0x00, 0x40),
            SppFrame(
                SppFrameType.WELCOME,
                bytes(0x01, 0x00, 0x00, 0x01, 0x40, 0x00),
            ).toBytes(),
        )
        assertArrayEquals(
            bytes(0xAA, 0x05, 0x00, 0x00, 0x00),
            SppFrame(SppFrameType.PING, ByteArray(0)).toBytes(),
        )
        assertArrayEquals(
            bytes(0xAA, 0x06, 0x00, 0x00, 0x00),
            SppFrame(SppFrameType.PONG, ByteArray(0)).toBytes(),
        )
        assertArrayEquals(
            bytes(0xAA, 0x01, 0x00, 0x01, 0x41, 0x41),
            SppFrame(SppFrameType.TEXT, "A".toByteArray(Charsets.UTF_8)).toBytes(),
        )
    }

    @Test
    fun `reader accepts a payload delivered one byte at a time`() {
        val payload = "逐 byte 中文 🙂".toByteArray(Charsets.UTF_8)
        val encoded = SppFrame(SppFrameType.TOUCH, payload).toBytes()

        val decoded = SppFrame.readFrom(OneByteAtATimeInputStream(encoded))

        assertEquals(SppFrameType.TOUCH, decoded.type)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun `reader skips noise before magic`() {
        val encoded = SppFrame(SppFrameType.CONTROL, bytes(0x10, 0x20, 0x30)).toBytes()
        val noisy = bytes(0x00, 0x12, 0x7F) + encoded

        val decoded = SppFrame.readFrom(ByteArrayInputStream(noisy))

        assertEquals(SppFrameType.CONTROL, decoded.type)
        assertArrayEquals(bytes(0x10, 0x20, 0x30), decoded.payload)
    }

    @Test
    fun `reader rejects checksum mismatch`() {
        val encoded = SppFrame(SppFrameType.TEXT, bytes(0x01, 0x02, 0x03)).toBytes()
        encoded[4] = (encoded[4] + 1).toByte()

        assertThrows(IOException::class.java) {
            SppFrame.readFrom(ByteArrayInputStream(encoded))
        }
    }

    @Test
    fun `reader rejects declared payload above sixteen kibibytes`() {
        val oversizedHeader = bytes(
            0xAA,
            SppFrameType.TEXT.toInt(),
            0x40,
            0x01,
        )

        assertThrows(IOException::class.java) {
            SppFrame.readFrom(ByteArrayInputStream(oversizedHeader))
        }
    }

    @Test
    fun `encoder rejects payload above sixteen kibibytes`() {
        assertThrows(IllegalArgumentException::class.java) {
            SppFrame(
                SppFrameType.TEXT,
                ByteArray(SppFrame.MAX_PAYLOAD_SIZE + 1),
            ).toBytes()
        }
    }

    @Test
    fun `reader never returns a frame from any truncated boundary`() {
        val encoded = SppFrame(
            SppFrameType.TEXT,
            "truncated 🙂".toByteArray(Charsets.UTF_8),
        ).toBytes()

        for (length in 0 until encoded.size) {
            assertThrows("length=$length", EOFException::class.java) {
                SppFrame.readFrom(ByteArrayInputStream(encoded.copyOf(length)))
            }
        }
    }

    private class OneByteAtATimeInputStream(bytes: ByteArray) : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)

        override fun read(): Int = delegate.read()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            if (length == 0) 0 else delegate.read(buffer, offset, 1)
    }

    private companion object {
        fun bytes(vararg values: Int): ByteArray =
            ByteArray(values.size) { index -> values[index].toByte() }
    }
}
