package io.github.daoheyan.btyport.receiver.protocol

import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.protocol.SppProtocolException
import io.github.daoheyan.btyport.receiver.ime.DeliveryResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.util.Collections

class SppReceiverSessionTest {
    @Test
    fun `valid sender HELLO writes and flushes exact WELCOME before establishment`() {
        val output = RecordingOutputStream()
        val observer = RecordingObserver { assertTrue(output.flushed) }
        val session = newSession(
            incoming = HELLO_GOLDEN,
            output = output,
            observer = observer,
        )

        session.run()

        assertArrayEquals(WELCOME_GOLDEN, output.bytes())
        assertEquals(1, output.flushCount)
        assertEquals(1, observer.establishedCount)
    }

    @Test
    fun `PING before HELLO gets PONG and does not establish session`() {
        val output = RecordingOutputStream()
        val observer = RecordingObserver()
        val session = newSession(
            incoming = PING_GOLDEN,
            output = output,
            observer = observer,
        )

        session.run()

        assertArrayEquals(PONG_GOLDEN, output.bytes())
        assertEquals(0, observer.establishedCount)
    }

    @Test
    fun `input frames before HELLO are protocol violations`() {
        val inputFrames = listOf(
            staged(1, "must-not-deliver").first(),
            SppFrame(SppFrameType.CONTROL, "device_name:Pixel".toByteArray()).toBytes(),
            SppFrame(SppFrameType.TOUCH, byteArrayOf(0)).toBytes(),
        )

        inputFrames.forEach { frame ->
            val delivered = mutableListOf<String>()
            val output = RecordingOutputStream()
            val session = newSession(
                incoming = frame,
                output = output,
                delivered = delivered,
            )

            assertThrows(SppProtocolException::class.java) { session.run() }
            assertTrue(delivered.isEmpty())
            assertArrayEquals(ByteArray(0), output.bytes())
        }
    }

    @Test
    fun `staged text delivers CJK and emoji exactly and acknowledges its ID`() {
        val expected = "中文、日本語、한국어 🙂👨‍👩‍👧"
        val output = RecordingOutputStream()
        val delivered = mutableListOf<String>()
        val session = newSession(
            incoming = HELLO_GOLDEN + staged(7, expected, chunkBytes = 5).join(),
            output = output,
            delivered = delivered,
        )

        session.run()

        assertEquals(listOf(expected), delivered)
        assertArrayEquals(WELCOME_GOLDEN + result(7, 0), output.bytes())
    }

    @Test
    fun `sender device name CONTROL is ignored and following text is delivered`() {
        val expected = "控制封包後仍可輸入 🙂"
        val incoming = HELLO_GOLDEN +
            SppFrame(
                SppFrameType.CONTROL,
                "device_name:Pixel 9".toByteArray(Charsets.UTF_8),
            ).toBytes() +
            staged(1, expected).join()
        val delivered = mutableListOf<String>()
        val session = newSession(incoming = incoming, delivered = delivered)

        session.run()

        assertEquals(listOf(expected), delivered)
    }

    @Test
    fun `unsupported established frames are ignored and PING still gets PONG`() {
        val expected = "still connected"
        val incoming = HELLO_GOLDEN +
            SppFrame(SppFrameType.TOUCH, bytes(0x01)).toBytes() +
            SppFrame(SppFrameType.RESPONSE, bytes(0x02)).toBytes() +
            SppFrame(SppFrameType.PONG, ByteArray(0)).toBytes() +
            SppFrame(0x7F, bytes(0x03)).toBytes() +
            PING_GOLDEN +
            staged(2, expected).join()
        val delivered = mutableListOf<String>()
        val output = RecordingOutputStream()
        val session = newSession(incoming, output, delivered)

        session.run()

        assertArrayEquals(WELCOME_GOLDEN + PONG_GOLDEN + result(2, 0), output.bytes())
        assertEquals(listOf(expected), delivered)
    }

    @Test
    fun `text refused before commit answers status 1 and keeps the session`() {
        val output = RecordingOutputStream()
        val results = ArrayDeque(listOf(DeliveryResult.SENSITIVE_FIELD, DeliveryResult.ACCEPTED))
        val session = SppReceiverSession(
            input = ByteArrayInputStream(
                HELLO_GOLDEN + staged(3, "password drop").join() + PING_GOLDEN + staged(4, "next field").join(),
            ),
            output = output,
            captureTextTarget = { { results.removeFirst() } },
        )

        session.run()

        assertTrue(results.isEmpty())
        assertArrayEquals(WELCOME_GOLDEN + result(3, 1) + PONG_GOLDEN + result(4, 0), output.bytes())
    }

    @Test
    fun `every refusal before commit is definite and only claimed commits are not`() {
        val uncertain = setOf(DeliveryResult.DELIVERY_INDETERMINATE, DeliveryResult.INPUT_CONNECTION_REJECTED)
        DeliveryResult.values().filter { it != DeliveryResult.ACCEPTED }.forEach { refusal ->
            val output = RecordingOutputStream()
            val session = SppReceiverSession(
                input = ByteArrayInputStream(HELLO_GOLDEN + staged(5, "x").join() + PING_GOLDEN),
                output = output,
                captureTextTarget = { { refusal } },
            )
            if (refusal in uncertain) {
                assertThrows(refusal.name, SppProtocolException::class.java) { session.run() }
                assertArrayEquals(refusal.name, WELCOME_GOLDEN, output.bytes())
            } else {
                session.run()
                assertArrayEquals(refusal.name, WELCOME_GOLDEN + result(5, 1) + PONG_GOLDEN, output.bytes())
            }
        }
    }

    @Test
    fun `v1 TEXT closes the session without delivery`() {
        val delivered = mutableListOf<String>()
        val session = newSession(
            incoming = HELLO_GOLDEN + SppFrame(SppFrameType.TEXT, "v1".toByteArray()).toBytes(),
            delivered = delivered,
        )

        assertThrows(SppProtocolException::class.java) { session.run() }

        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `staged text up to the advertised ceiling is accepted`() {
        val expected = "a".repeat(SppProtocol.MAX_STAGED_TEXT_BYTES)
        val delivered = mutableListOf<String>()
        val session = newSession(
            incoming = HELLO_GOLDEN + staged(4, expected, chunkBytes = SppFrame.MAX_PAYLOAD_SIZE - 8).join(),
            delivered = delivered,
        )

        session.run()

        assertEquals(listOf(expected), delivered)
    }

    @Test
    fun `duplicate HELLO after establishment is rejected`() {
        val observer = RecordingObserver()
        val session = newSession(
            incoming = HELLO_GOLDEN + HELLO_GOLDEN,
            observer = observer,
        )

        assertThrows(SppProtocolException::class.java) { session.run() }

        assertEquals(1, observer.establishedCount)
    }

    @Test
    fun `failed WELCOME flush never reports establishment`() {
        val observer = RecordingObserver()
        val session = newSession(
            incoming = HELLO_GOLDEN,
            output = FlushFailingOutputStream(),
            observer = observer,
        )

        assertThrows(IOException::class.java) { session.run() }

        assertEquals(0, observer.establishedCount)
    }

    @Test
    fun `focus change during upload refuses old text and next transaction uses new field`() {
        var editor = 1
        var captures = 0
        val delivered = mutableListOf<String>()
        val old = staged(1, "old field")
        val output = RecordingOutputStream()
        val input = scriptedInput(
            HELLO_GOLDEN to {},
            old[0] to {},
            old[1] to { editor = 2 },
            old[2] to {},
            staged(2, "new field").join() to {},
        )
        SppReceiverSession(
            input = input,
            output = output,
            captureTextTarget = {
                captures++
                val capturedEditor = editor
                { text ->
                    if (editor != capturedEditor) DeliveryResult.STALE_EDITOR else {
                        delivered += text
                        DeliveryResult.ACCEPTED
                    }
                }
            },
        ).run()

        assertEquals(2, captures)
        assertEquals(listOf("new field"), delivered)
        assertArrayEquals(WELCOME_GOLDEN + result(1, 1) + result(2, 0), output.bytes())
    }

    @Test
    fun `PING does not keep staged text alive at the fifteen second deadline`() {
        var now = 0L
        val transaction = staged(1, "expired")
        val delivered = mutableListOf<String>()
        val output = RecordingOutputStream()
        val session = SppReceiverSession(
            input = scriptedInput(
                HELLO_GOLDEN to {},
                transaction[0] to {},
                transaction[1] to {},
                PING_GOLDEN to { now = 10_000L },
                PING_GOLDEN to { now = 14_999L },
                transaction[2] to { now = 15_000L },
            ),
            output = output,
            captureTextTarget = { { text -> delivered += text; DeliveryResult.ACCEPTED } },
            clockMillis = { now },
        )

        assertThrows(SppProtocolException::class.java) { session.run() }
        assertTrue(delivered.isEmpty())
        assertArrayEquals(WELCOME_GOLDEN + PONG_GOLDEN + PONG_GOLDEN, output.bytes())
    }

    @Test
    fun `each chunk refreshes the transaction deadline`() {
        var now = 0L
        val transaction = staged(1, "ab", chunkBytes = 1)
        val delivered = mutableListOf<String>()
        val output = RecordingOutputStream()
        SppReceiverSession(
            input = scriptedInput(
                HELLO_GOLDEN to {},
                transaction[0] to {},
                transaction[1] to { now = 10_000L },
                transaction[2] to { now = 20_000L },
                transaction[3] to { now = 30_000L },
            ),
            output = output,
            captureTextTarget = { { text -> delivered += text; DeliveryResult.ACCEPTED } },
            clockMillis = { now },
        ).run()

        assertEquals(listOf("ab"), delivered)
        assertArrayEquals(WELCOME_GOLDEN + result(1, 0), output.bytes())
    }

    @Test
    fun `expired transaction is discarded before a new BEGIN`() {
        var now = 0L
        val old = staged(1, "expired")
        val delivered = mutableListOf<String>()
        val output = RecordingOutputStream()
        SppReceiverSession(
            input = scriptedInput(
                HELLO_GOLDEN to {},
                old[0] to {},
                old[1] to {},
                PING_GOLDEN to { now = 10_000L },
                staged(2, "fresh").join() to { now = 16_000L },
            ),
            output = output,
            captureTextTarget = { { text -> delivered += text; DeliveryResult.ACCEPTED } },
            clockMillis = { now },
        ).run()

        assertEquals(listOf("fresh"), delivered)
        assertArrayEquals(WELCOME_GOLDEN + PONG_GOLDEN + result(2, 0), output.bytes())
    }

    @Test
    fun `KEY_ACTION is rejected when editKeys is not advertised`() {
        val edits = mutableListOf<Pair<Byte, Int>>()
        val output = RecordingOutputStream()
        val actionFrame = SppFrame(
            SppFrameType.KEY_ACTION,
            SppProtocol.keyActionPayload(7, SppProtocol.KEY_ACTION_BACKSPACE, 2),
        ).toBytes()

        assertThrows(SppProtocolException::class.java) {
            SppReceiverSession(
                input = ByteArrayInputStream(HELLO_GOLDEN + actionFrame),
                output = output,
                captureTextTarget = { { DeliveryResult.ACCEPTED } },
                captureEditTarget = { { action, count ->
                    edits += action to count
                    DeliveryResult.ACCEPTED
                } },
            ).run()
        }
        assertTrue(edits.isEmpty())
        assertArrayEquals(WELCOME_GOLDEN, output.bytes())
    }

    @Test
    fun `KEY_ACTION delivers backspace and enter and definite rejection keeps session open`() {
        val edits = mutableListOf<Pair<Byte, Int>>()
        var nextResult = DeliveryResult.ACCEPTED
        val output = RecordingOutputStream()
        val backspaces = SppFrame(
            SppFrameType.KEY_ACTION,
            SppProtocol.keyActionPayload(7, SppProtocol.KEY_ACTION_BACKSPACE, 2),
        ).toBytes()
        val rejectedEnter = SppFrame(
            SppFrameType.KEY_ACTION,
            SppProtocol.keyActionPayload(8, SppProtocol.KEY_ACTION_ENTER, 1),
        ).toBytes()
        val acceptedEnter = SppFrame(
            SppFrameType.KEY_ACTION,
            SppProtocol.keyActionPayload(9, SppProtocol.KEY_ACTION_ENTER, 1),
        ).toBytes()
        SppReceiverSession(
            input = scriptedInput(
                HELLO_GOLDEN to {},
                backspaces to {},
                rejectedEnter to { nextResult = DeliveryResult.SENSITIVE_FIELD },
                acceptedEnter to { nextResult = DeliveryResult.ACCEPTED },
            ),
            output = output,
            captureTextTarget = { { DeliveryResult.ACCEPTED } },
            captureEditTarget = { { action, count ->
                edits += action to count
                nextResult
            } },
            capabilities = EDIT_KEYS_CAPABILITIES,
        ).run()

        assertEquals(
            listOf(
                SppProtocol.KEY_ACTION_BACKSPACE to 2,
                SppProtocol.KEY_ACTION_ENTER to 1,
                SppProtocol.KEY_ACTION_ENTER to 1,
            ),
            edits,
        )
        assertArrayEquals(
            WELCOME_EDIT_KEYS_GOLDEN + keyResult(7, 0) + keyResult(8, 1) + keyResult(9, 0),
            output.bytes(),
        )
    }

    @Test
    fun `KEY_ACTION rejects pre-handshake interleaved staged and indeterminate delivery`() {
        val actionFrame = SppFrame(
            SppFrameType.KEY_ACTION,
            SppProtocol.keyActionPayload(3, SppProtocol.KEY_ACTION_BACKSPACE, 1),
        ).toBytes()

        assertThrows(SppProtocolException::class.java) {
            newSession(incoming = actionFrame, capabilities = EDIT_KEYS_CAPABILITIES).run()
        }
        assertThrows(SppProtocolException::class.java) {
            newSession(
                incoming = HELLO_GOLDEN + staged(1, "active")[0] + actionFrame,
                capabilities = EDIT_KEYS_CAPABILITIES,
            ).run()
        }

        val indeterminateOutput = RecordingOutputStream()
        assertThrows(SppProtocolException::class.java) {
            SppReceiverSession(
                input = ByteArrayInputStream(HELLO_GOLDEN + actionFrame),
                output = indeterminateOutput,
                captureTextTarget = { { DeliveryResult.ACCEPTED } },
                captureEditTarget = { { _, _ -> DeliveryResult.INPUT_CONNECTION_REJECTED } },
                capabilities = EDIT_KEYS_CAPABILITIES,
            ).run()
        }
        assertArrayEquals(WELCOME_EDIT_KEYS_GOLDEN, indeterminateOutput.bytes())
    }

    /** Run events at wire boundaries without sleeps or changing the production parser. */
    private fun scriptedInput(vararg steps: Pair<ByteArray, () -> Unit>): InputStream =
        SequenceInputStream(Collections.enumeration(steps.map { (bytes, beforeRead) ->
            object : ByteArrayInputStream(bytes) {
                private var started = false

                override fun read(): Int {
                    if (!started) {
                        started = true
                        beforeRead()
                    }
                    return super.read()
                }
            }
        }))

    private fun newSession(
        incoming: ByteArray,
        output: OutputStream = RecordingOutputStream(),
        delivered: MutableList<String> = mutableListOf(),
        observer: SppReceiverSession.Observer = SppReceiverSession.Observer.None,
        capabilities: Int = SppReceiverProtocol.CAPABILITIES,
    ): SppReceiverSession = SppReceiverSession(
        input = ByteArrayInputStream(incoming),
        output = output,
        captureTextTarget = { { text ->
            delivered += text
            DeliveryResult.ACCEPTED
        } },
        observer = observer,
        capabilities = capabilities,
    )

    private class RecordingOutputStream : OutputStream() {
        private val delegate = ByteArrayOutputStream()
        var flushCount = 0
            private set
        val flushed: Boolean get() = flushCount > 0

        override fun write(value: Int) = delegate.write(value)

        override fun write(buffer: ByteArray, offset: Int, length: Int) =
            delegate.write(buffer, offset, length)

        override fun flush() {
            flushCount++
        }

        fun bytes(): ByteArray = delegate.toByteArray()
    }

    private class FlushFailingOutputStream : OutputStream() {
        override fun write(value: Int) = Unit

        override fun flush(): Unit = throw IOException("flush failed")
    }

    private class RecordingObserver(
        private val onEstablishedCallback: () -> Unit = {},
    ) : SppReceiverSession.Observer {
        var establishedCount = 0
            private set

        override fun onEstablished() {
            onEstablishedCallback()
            establishedCount++
        }

        override fun onEstablishedFrame() = Unit
        override fun onWriteStarted() = Unit
        override fun onWriteFinished() = Unit
    }

    private companion object {
        const val EDIT_KEYS_CAPABILITIES = SppReceiverProtocol.CAPABILITIES or SppReceiverProtocol.CAP_EDIT_KEYS
        val HELLO_GOLDEN = bytes(0xAA, 0x07, 0x00, 0x03, 0x01, 0x00, 0x00, 0x01)
        val WELCOME_GOLDEN =
            bytes(0xAA, 0x08, 0x00, 0x06, 0x01, 0x00, 0x00, 0xA1, 0x40, 0x00, 0xE0)
        val WELCOME_EDIT_KEYS_GOLDEN =
            SppFrame(SppFrameType.WELCOME, SppReceiverProtocol.welcomePayload(EDIT_KEYS_CAPABILITIES)).toBytes()
        val PING_GOLDEN = bytes(0xAA, 0x05, 0x00, 0x00, 0x00)
        val PONG_GOLDEN = bytes(0xAA, 0x06, 0x00, 0x00, 0x00)

        fun bytes(vararg values: Int): ByteArray =
            ByteArray(values.size) { index -> values[index].toByte() }

        /** BEGIN, CHUNKs and COMMIT wire frames, with an independent FNV-1a 64 of the text. */
        fun staged(id: Int, text: String, chunkBytes: Int = 1024): List<ByteArray> {
            val data = text.toByteArray(Charsets.UTF_8)
            var hash = java.math.BigInteger("14695981039346656037")
            val mask = java.math.BigInteger.ONE.shiftLeft(64).subtract(java.math.BigInteger.ONE)
            for (byte in data) {
                hash = hash.xor(java.math.BigInteger.valueOf(byte.toLong() and 0xFF))
                    .multiply(java.math.BigInteger("1099511628211")).and(mask)
            }
            val begin = ByteBuffer.allocate(16).putInt(id).putInt(data.size).putLong(hash.toLong()).array()
            val frames = mutableListOf(SppFrame(SppFrameType.TEXT_BEGIN, begin).toBytes())
            for (offset in data.indices step chunkBytes) {
                val part = data.copyOfRange(offset, minOf(data.size, offset + chunkBytes))
                val payload = ByteBuffer.allocate(8 + part.size).putInt(id).putInt(offset).put(part).array()
                frames += SppFrame(SppFrameType.TEXT_CHUNK, payload).toBytes()
            }
            frames += SppFrame(SppFrameType.TEXT_COMMIT, ByteBuffer.allocate(4).putInt(id).array()).toBytes()
            return frames
        }

        fun List<ByteArray>.join(): ByteArray = fold(ByteArray(0)) { all, frame -> all + frame }

        fun result(id: Int, status: Int): ByteArray =
            SppFrame(SppFrameType.TEXT_RESULT, ByteBuffer.allocate(5).putInt(id).put(status.toByte()).array()).toBytes()

        fun keyResult(id: Int, status: Int): ByteArray =
            SppFrame(SppFrameType.KEY_ACTION_RESULT, SppProtocol.keyActionResult(id, status)).toBytes()
    }
}
