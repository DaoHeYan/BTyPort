package io.github.daoheyan.btyport.spp

import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.StagedText
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SharedProtocolFixtureTest {
    @Test fun allFrameTypesAndWireBytesMatchTheSharedContractWithFragmentedReads() {
        for (fixture in ProtocolFixtures.frames.values) {
            val productionType = SppFrameType::class.java.getField(fixture.kind).getByte(null)
            assertEquals(fixture.name, fixture.type, productionType)
            assertArrayEquals(fixture.name, fixture.wire, SppFrame(productionType, fixture.payload).toBytes())
            val input = object : ByteArrayInputStream(fixture.wire) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    super.read(bytes, offset, minOf(length, 2))
            }
            val decoded = SppFrame.readFrom(input)
            assertEquals(fixture.name, fixture.type, decoded.type)
            assertArrayEquals(fixture.name, fixture.payload, decoded.payload)
            assertEquals("${fixture.name}: trailing byte", 0, input.available())
        }
    }

    @Test fun brokenOrTruncatedWireCannotBeReturnedAsAFrame() {
        for (row in ProtocolFixtures.rows("wire-errors.tsv")) {
            try {
                SppFrame.readFrom(ByteArrayInputStream(ProtocolFixtures.hex(row[1])))
                fail("${row[0]} was accepted")
            } catch (_: IOException) { /* Corruption or EOF cannot produce a frame. */ }
        }
    }

    @Test fun stagedSenderProducesTheExactSharedTransactionIncludingUnsignedIdAndSplitUtf8() {
        val chunks = listOf("chunk_first", "chunk_last").map { ProtocolFixtures.frame(it).payload.copyOfRange(8, ProtocolFixtures.frame(it).payload.size) }
        val id = ByteBuffer.wrap(ProtocolFixtures.frame("begin").payload).int
        val actual = StagedText.frames(id, chunks)
        val expected = listOf("begin", "chunk_first", "chunk_last", "commit")
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (name, frame) -> assertArrayEquals(name, ProtocolFixtures.frame(name).wire, frame.toBytes()) }
    }

    @Test fun sharedResultsConfirmOnlyTheMatchingTransactionAndNeverAHeartbeat() = runBlocking {
        val chunks = listOf("chunk_first", "chunk_last").map { ProtocolFixtures.frame(it).payload.drop(8).toByteArray() }
        val id = ByteBuffer.wrap(ProtocolFixtures.frame("begin").payload).int
        for (row in ProtocolFixtures.rows("receipts.tsv")) {
            val outbox = SppOutbox()
            val receipt = outbox.sendStaged(id, StagedText.frames(id, chunks))
            val output = ByteArrayOutputStream()
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(output) }
            try {
                val expected = listOf("begin", "chunk_first", "chunk_last", "commit")
                    .flatMap { ProtocolFixtures.frame(it).wire.toList() }.toByteArray()
                assertArrayEquals(row[0], expected, output.toByteArray())
                for (name in ProtocolFixtures.names(row[1])) {
                    val fixture = ProtocolFixtures.frame(name)
                    val frame = SppFrame.readFrom(ByteArrayInputStream(fixture.wire))
                    // PONG never reaches the outbox; only an ID result can settle the transaction.
                    if (frame.type != SppFrameType.PONG) outbox.onTextResult(frame.payload)
                }
                if (row[2] == "pending") assertFalse(row[0], receipt.isCompleted)
                else {
                    assertTrue(row[0], receipt.isCompleted)
                    assertEquals(row[0], row[2].toBooleanStrict(), receipt.await())
                }
            } finally {
                outbox.close()
                writer.cancel()
            }
        }
    }
}
