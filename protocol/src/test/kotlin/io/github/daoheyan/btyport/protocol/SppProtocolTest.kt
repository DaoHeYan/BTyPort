package io.github.daoheyan.btyport.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SppProtocolTest {
    @Test
    fun `HELLO accepts empty or strict UTF-8 device name`() {
        assertNull(SppProtocol.validateHello(bytes(0x01, 0x00, 0x00)))

        val name = "發送端🙂"
        val encodedName = name.toByteArray(Charsets.UTF_8)
        val payload = bytes(0x01, 0x00, encodedName.size) + encodedName
        assertEquals(name, SppProtocol.validateHello(payload))
    }

    @Test
    fun `HELLO rejects unsupported versions`() {
        listOf(
            bytes(0x02, 0x00, 0x00),
            bytes(0x01, 0x01, 0x00),
        ).forEach { payload ->
            assertThrows(SppProtocolException::class.java) {
                SppProtocol.validateHello(payload)
            }
        }
    }

    @Test
    fun `HELLO rejects truncated and mismatched name lengths`() {
        listOf(
            bytes(0x01, 0x00),
            bytes(0x01, 0x00, 0x02, 0x41),
            bytes(0x01, 0x00, 0x00, 0x41),
        ).forEach { payload ->
            assertThrows(SppProtocolException::class.java) {
                SppProtocol.validateHello(payload)
            }
        }
    }

    @Test
    fun `HELLO rejects names above protocol limit`() {
        val name = ByteArray(SppProtocol.MAX_HELLO_NAME_BYTES + 1) { 0x41 }
        val payload = bytes(0x01, 0x00, name.size) + name

        assertThrows(SppProtocolException::class.java) {
            SppProtocol.validateHello(payload)
        }
    }

    @Test
    fun `HELLO rejects malformed UTF-8 name`() {
        val payload = bytes(0x01, 0x00, 0x02, 0xC3, 0x28)

        assertThrows(SppProtocolException::class.java) {
            SppProtocol.validateHello(payload)
        }
    }

    @Test
    fun `staged text frames round-trip through StagedTextAssembler`() {
        val text = "Hello 中文 🙂 🏴󠁧󠁢󠁳󠁣󠁴󠁿\nsecond"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val frames = StagedText.frames(42, listOf(bytes.copyOfRange(0, 8), bytes.copyOfRange(8, bytes.size)))
        val assembler = StagedTextAssembler { 0L }

        assembler.begin(frames.first().payload)
        assertTrue(assembler.isActive)
        frames.drop(1).dropLast(1).forEach { assembler.chunk(it.payload) }
        val (id, decodedBytes) = assembler.commit(frames.last().payload)
        assertFalse(assembler.isActive)

        assertEquals(42, id)
        assertArrayEquals(bytes, decodedBytes)
        assertEquals(text, SppProtocol.decodeStrictUtf8(decodedBytes))
    }

    @Test
    fun `KEY_ACTION payload round-trips and validates id action and count`() {
        val encoded = SppProtocol.keyActionPayload(0x89ABCDEF.toInt(), SppProtocol.KEY_ACTION_BACKSPACE, 2)
        val parsed = SppProtocol.parseKeyAction(encoded)
        assertEquals(KeyAction(0x89ABCDEF.toInt(), SppProtocol.KEY_ACTION_BACKSPACE, 2), parsed)

        val enter = SppProtocol.parseKeyAction(
            SppProtocol.keyActionPayload(7, SppProtocol.KEY_ACTION_ENTER, SppProtocol.MAX_KEY_ACTION_COUNT),
        )
        assertEquals(KeyAction(7, SppProtocol.KEY_ACTION_ENTER, SppProtocol.MAX_KEY_ACTION_COUNT), enter)

        listOf(
            ByteArray(6),
            ByteArray(8),
            bytes(0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01),
            bytes(0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x01),
            bytes(0x00, 0x00, 0x00, 0x01, 0x03, 0x00, 0x01),
            bytes(0x00, 0x00, 0x00, 0x01, 0x01, 0x00, 0x00),
            bytes(0x00, 0x00, 0x00, 0x01, 0x01, 0x04, 0x01),
        ).forEach { invalid ->
            assertThrows(SppProtocolException::class.java) {
                SppProtocol.parseKeyAction(invalid)
            }
        }
    }

    @Test
    fun `StagedText nextNonZeroId skips zero across -1 wraparound`() {
        val counter = AtomicInteger(-2)
        assertEquals(-1, StagedText.nextNonZeroId(counter))
        assertEquals(1, StagedText.nextNonZeroId(counter))
        assertEquals(2, StagedText.nextNonZeroId(counter))

        val maxCounter = AtomicInteger(Int.MAX_VALUE)
        assertEquals(Int.MIN_VALUE, StagedText.nextNonZeroId(maxCounter))
        assertNotEquals(0, StagedText.id())
    }

    @Test
    fun `HELLO payload uses protocol version and optional UTF-8 name`() {
        assertArrayEquals(bytes(0x01, 0x00, 0x00), SppProtocol.helloPayload())
        assertArrayEquals(bytes(0x01, 0x00, 0x00), SppProtocol.helloPayload(""))

        val name = "發送端🙂"
        val payload = SppProtocol.helloPayload(name)
        val encoded = name.toByteArray(Charsets.UTF_8)
        assertArrayEquals(bytes(0x01, 0x00, encoded.size) + encoded, payload)
        // The builder and receiver validator agree on the same wire layout.
        assertEquals(name, SppProtocol.validateHello(payload))
    }

    @Test
    fun `HELLO payload rejects names above protocol limit`() {
        val atLimit = "A".repeat(SppProtocol.MAX_HELLO_NAME_BYTES)
        assertEquals(3 + SppProtocol.MAX_HELLO_NAME_BYTES, SppProtocol.helloPayload(atLimit).size)
        assertThrows(IllegalArgumentException::class.java) {
            SppProtocol.helloPayload(atLimit + "A")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SppProtocol.helloPayload("\uD800")
        }
    }

    @Test
    fun `WELCOME parses legacy four-byte and standard six-byte payloads`() {
        val legacy = SppProtocol.parseWelcome(bytes(0x01, 0x00, 0x00, 0x21))
        assertEquals(1, legacy.major)
        assertEquals(0, legacy.minor)
        assertTrue(legacy.capabilities.meetsBaseline)
        assertEquals(SppFrame.MAX_PAYLOAD_SIZE, legacy.maxRecvBytes)

        val standard = SppProtocol.parseWelcome(bytes(0x01, 0x03, 0x19, 0xEF, 0x40, 0x00))
        assertEquals(3, standard.minor)
        assertTrue(standard.capabilities.editKeys)
        assertTrue(standard.capabilities.fineScroll)
        assertTrue(standard.capabilities.mediaControl)
        assertEquals(0x4000, standard.maxRecvBytes)

        val helper107 = SppProtocol.parseWelcome(bytes(0x01, 0x00, 0x09, 0xEF, 0x40, 0x00))
        assertTrue(helper107.capabilities.scroll)
        assertFalse(helper107.capabilities.fineScroll)

        assertEquals(24, SppProtocol.parseWelcome(bytes(0x01, 0x00, 0x00, 0x61, 0x00, 24)).maxRecvBytes)
    }

    @Test
    fun `WELCOME builder and parser agree on the wire layout`() {
        assertArrayEquals(bytes(0x01, 0x00, 0x00, 0xA1, 0x40, 0x00), SppProtocol.welcomePayload(0x00A1))
        val parsed = SppProtocol.parseWelcome(SppProtocol.welcomePayload(0x19EF, 512))
        assertEquals(0x19EF, parsed.capabilities.bitmap.toInt() and 0xFFFF)
        assertEquals(512, parsed.maxRecvBytes)
        assertThrows(IllegalArgumentException::class.java) { SppProtocol.welcomePayload(0x1_0000) }
        assertThrows(IllegalArgumentException::class.java) { SppProtocol.welcomePayload(0x21, 0) }
    }

    @Test
    fun `WELCOME falls back to local limit for zero or oversized receive size`() {
        assertEquals(SppFrame.MAX_PAYLOAD_SIZE,
            SppProtocol.parseWelcome(bytes(0x01, 0x00, 0x00, 0x21, 0x00, 0x00)).maxRecvBytes)
        assertEquals(SppFrame.MAX_PAYLOAD_SIZE,
            SppProtocol.parseWelcome(bytes(0x01, 0x00, 0x00, 0x21, 0xFF, 0xFF)).maxRecvBytes)
        assertEquals(512, SppProtocol.parseWelcome(bytes(0x01, 0x00, 0x00, 0x21, 0x40, 0x00), 512).maxRecvBytes)
        assertEquals(256, SppProtocol.parseWelcome(bytes(0x01, 0x00, 0x00, 0x21, 0x01, 0x00), 512).maxRecvBytes)
    }

    @Test
    fun `WELCOME reports incompatible peers distinctly`() {
        listOf(
            bytes(),
            bytes(0x01, 0x00, 0x00),
            bytes(0x02, 0x00, 0x00, 0x21),
            bytes(0x00, 0x00, 0x00, 0x21),
            bytes(0x01, 0x00, 0x00, 0x01), // staged text (bit 5) missing
            bytes(0x01, 0x00, 0x00, 0x20), // text (bit 0) missing
        ).forEach { payload ->
            val error = assertThrows(SppIncompatiblePeerException::class.java) {
                SppProtocol.parseWelcome(payload)
            }
            assertTrue(error is SppProtocolException)
        }
    }

    @Test
    fun `CONTROL payloads keep the shared wire strings`() {
        assertArrayEquals("media_key:volume_up".toByteArray(Charsets.UTF_8),
            SppProtocol.mediaKeyControlPayload("volume_up"))
        assertTrue(SppProtocol.isPointerFallbackHidControl("pointer_fallback:hid".toByteArray(Charsets.UTF_8)))
        assertFalse(SppProtocol.isPointerFallbackHidControl("pointer_fallback:spp".toByteArray(Charsets.UTF_8)))
        assertFalse(SppProtocol.isPointerFallbackHidControl(ByteArray(0)))
    }

    private companion object {
        fun bytes(vararg values: Int): ByteArray =
            ByteArray(values.size) { index -> values[index].toByte() }
    }
}
