package io.github.daoheyan.btyport.receiver.protocol

import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.receiver.ime.DeliveryResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

/**
 * The shared protocol/fixtures. This receiver accepts text like the Linux receivers, so it
 * must match the `linux_*` columns, except that its WELCOME also advertises definite
 * rejection (bit 7).
 */
class ProtocolFixtureTest {
    private class Frame(val kind: String, val type: Byte, val payload: ByteArray, val wire: ByteArray)

    private fun rows(file: String): List<List<String>> = checkNotNull(javaClass.getResourceAsStream("/$file")) {
        "Missing shared protocol fixture: $file"
    }.bufferedReader(Charsets.UTF_8).useLines { lines ->
        lines.filter { it.isNotBlank() && !it.startsWith('#') }.map { it.split('\t') }.toList()
    }

    private fun hex(value: String): ByteArray = if (value == "-") byteArrayOf() else
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun names(value: String): List<String> = if (value == "-") emptyList() else value.split(',')

    private val frames = rows("frames.tsv").associate { row ->
        row[0] to Frame(row[1], row[2].toInt(16).toByte(), hex(row[3]), hex(row[4]))
    }

    private fun wire(name: String) = if (name == "welcome") RECEIVER_WELCOME else frames.getValue(name).wire

    @Test fun everyFrameRoundTripsThroughTheCodec() {
        frames.forEach { (name, frame) ->
            assertArrayEquals(name, frame.wire, SppFrame(frame.type, frame.payload).toBytes())
            val read = SppFrame.readFrom(ByteArrayInputStream(frame.wire))
            assertEquals(name, frame.type, read.type)
            assertArrayEquals(name, frame.payload, read.payload)
        }
    }

    @Test fun welcomeIsTheLinuxBaselinePlusDefiniteRejection() {
        val linux = frames.getValue("welcome_linux").payload
        val receiver = SppFrame.readFrom(ByteArrayInputStream(RECEIVER_WELCOME)).payload
        assertArrayEquals(linux.copyOf(3), receiver.copyOf(3))
        assertEquals((linux[3].toInt() and 0xFF) or 0x80, receiver[3].toInt() and 0xFF)
        assertArrayEquals(linux.copyOfRange(4, 6), receiver.copyOfRange(4, 6))
        assertArrayEquals(receiver, SppReceiverProtocol.welcomePayload)
    }

    @Test fun refusalBeforeCommitIsTheSharedFailureResultAndKeepsTheSession() {
        val output = ByteArrayOutputStream()
        SppReceiverSession(
            input = ByteArrayInputStream(listOf("hello", "begin", "chunk_first", "chunk_last", "commit", "ping")
                .fold(ByteArray(0)) { all, frame -> all + wire(frame) }),
            output = output,
            captureTextTarget = { { DeliveryResult.SENSITIVE_FIELD } },
        ).run()
        val expected = listOf("welcome", "result_failure", "pong").fold(ByteArray(0)) { all, frame -> all + wire(frame) }
        assertArrayEquals(expected, output.toByteArray())
    }

    @Test fun sessionsMatchTheLinuxColumns() {
        val sessions = rows("sessions.tsv")
        assertEquals(22, sessions.size)
        sessions.forEach { row ->
            val name = row[0]
            val delivered = mutableListOf<ByteArray>()
            val output = ByteArrayOutputStream()
            val session = SppReceiverSession(
                input = ByteArrayInputStream(names(row[1]).fold(ByteArray(0)) { all, frame -> all + wire(frame) }),
                output = output,
                captureTextTarget = { { text -> delivered += text.toByteArray(Charsets.UTF_8); DeliveryResult.ACCEPTED } },
            )
            val outcome = try {
                session.run()
                "open"
            } catch (_: IOException) {
                "reject"
            }
            assertEquals(name, row[7], outcome)
            assertEquals(name, names(row[5]).map { it }, delivered.map { it.toHex() })
            val replies = names(row[6]).fold(ByteArray(0)) { all, frame -> all + wire(frame) }
            assertArrayEquals(name, replies, output.toByteArray())
        }
    }

    @Test fun damagedWireIsRejectedAndTruncatedWireEndsTheStream() {
        rows("wire-errors.tsv").forEach { row ->
            val error = runCatching { SppFrame.readFrom(ByteArrayInputStream(hex(row[1]))) }.exceptionOrNull()
            assertTrue(row[0], error is IOException)
            if (row[2] == "pending") assertTrue(row[0], error is EOFException)
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private companion object {
        /** caps=0x00A1, maxRecv=16384; written out so the codec under test does not produce it. */
        val RECEIVER_WELCOME = "AA080006010000A14000E0".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
