package io.github.daoheyan.btyport.spp

import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.StagedText
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SppOutboxCapacityTest {
    private val ping = SppFrame(SppFrameType.PING, byteArrayOf())

    @Test fun productionCountLimitFailsReceiptsAndRejectsReleaseWithoutReplay() = runBlocking {
        var overflows = 0
        val outbox = SppOutbox { overflows++ }
        val receipt = outbox.sendStaged(1, StagedText.frames(1, listOf(byteArrayOf(1))))
        repeat(SppOutbox.MAX_ENTRIES - 1) { assertTrue(outbox.send(ping)) }
        val release = TouchPacket().apply { contacts.add(TouchPacket.Contact(0, 5, 0, 0, 0)) }
        assertFalse(outbox.send(SppFrame(SppFrameType.TOUCH, release.toByteArray())))
        assertFalse(receipt.await())
        assertFalse(outbox.send(ping))
        assertEquals(1, overflows)
        val output = ByteArrayOutputStream()
        outbox.writeTo(output)
        assertEquals(0, output.size())
    }

    @Test fun activeWriteStillConsumesBudgetAndOverflowCallbackRunsOutsideLock() = runBlocking {
        val blocked = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val cleared = CountDownLatch(1)
        lateinit var outbox: SppOutbox
        outbox = SppOutbox(maxEntries = 2) {
            // A different thread can enter outbox during the controller callback.
            thread { outbox.close(); cleared.countDown() }
            assertTrue(cleared.await(5, TimeUnit.SECONDS))
            unblock.countDown()
        }
        val receipt = outbox.sendStaged(1, StagedText.frames(1, listOf(byteArrayOf(1))))
        val bytes = ByteArrayOutputStream()
        val writer = launch(Dispatchers.IO) {
            outbox.writeTo(object : OutputStream() {
                override fun write(value: Int) = error("Expected frames")
                override fun write(frame: ByteArray) {
                    bytes.write(frame)
                    blocked.countDown()
                    assertTrue(unblock.await(5, TimeUnit.SECONDS))
                }
            })
        }
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            assertTrue(outbox.send(ping))
            assertFalse(outbox.send(ping))
            assertFalse(receipt.await())
            withTimeout(5_000) { writer.join() }
            val input = ByteArrayInputStream(bytes.toByteArray())
            assertEquals(SppFrameType.TEXT_BEGIN, SppFrame.readFrom(input).type)
            assertEquals(0, input.available())
        } finally { unblock.countDown(); outbox.close(); writer.cancelAndJoin() }
    }

    @Test fun byteLimitIncludesFramingAndCancelledEntriesReturnCapacity() = runBlocking {
        var overflow = false
        // BEGIN(16+5) + CHUNK(9+5) + COMMIT(4+5) exactly fits; cancellation frees all three frames.
        val outbox = SppOutbox(maxWireBytes = 44) { overflow = true }
        repeat(20) { attempt ->
            val receipt = outbox.sendStaged(attempt + 1, StagedText.frames(attempt + 1, listOf(byteArrayOf(1))))
            assertFalse(receipt.isCompleted)
            assertTrue(outbox.cancelText(receipt))
            assertFalse(receipt.await())
        }
        val accepted = outbox.sendStaged(99, StagedText.frames(99, listOf(byteArrayOf(1))))
        assertFalse(outbox.send(ping))
        assertTrue(overflow)
        assertFalse(accepted.await())
    }

    @Test fun oversizedStagedBatchIsRejectedBeforeBeginIsWritten() = runBlocking {
        var overflows = 0
        val outbox = SppOutbox(maxWireBytes = 32) { overflows++ }
        val receipt = outbox.sendStaged(1, StagedText.frames(1, listOf(byteArrayOf(1))))
        assertFalse(receipt.await()) // 21 + 14 + 9 encoded bytes exceeds 32.
        val output = ByteArrayOutputStream()
        outbox.writeTo(output)
        assertEquals(0, output.size())
        assertEquals(1, overflows)
    }

    @Test fun maximumStagedTextFitsNormalAndSmallPeerFrames() = runBlocking {
        for (chunkSize in listOf(SppFrame.MAX_PAYLOAD_SIZE - 8, 24)) {
            val outbox = SppOutbox()
            val chunks = ByteArray(StagedText.MAX_BYTES).asList().chunked(chunkSize).map { it.toByteArray() }
            val receipt = outbox.sendStaged(3, StagedText.frames(3, chunks))
            assertFalse(receipt.isCompleted)
            val output = ByteArrayOutputStream()
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(output) }
            assertTrue(output.size().toLong() <= SppOutbox.MAX_WIRE_BYTES)
            outbox.onTextResult(byteArrayOf(0, 0, 0, 3, 0))
            assertTrue(receipt.await())
            outbox.close(); writer.cancelAndJoin()
        }
    }

    @Test fun drainedAndAcknowledgedEntriesReturnCapacityRepeatedly() = runBlocking {
        val outbox = SppOutbox(maxEntries = 1, maxWireBytes = 44)
        repeat(20) { attempt ->
            val id = attempt + 1
            val receipt = outbox.sendStaged(id, StagedText.frames(id, listOf(byteArrayOf(1))))
            assertFalse(receipt.isCompleted)
            val output = object : OutputStream() {
                override fun write(value: Int) = error("Expected frames")
                override fun write(frame: ByteArray) {
                    if (frame[1] == SppFrameType.TEXT_COMMIT)
                        outbox.onTextResult(java.nio.ByteBuffer.allocate(5).putInt(id).put(0.toByte()).array())
                }
            }
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(output) }
            assertTrue(receipt.await())
            writer.cancelAndJoin()
        }
        outbox.close()
    }

    @Test fun missingStagedResultsCannotAccumulatePayloadOrUnlimitedReceipts() = runBlocking {
        var overflows = 0
        val outbox = SppOutbox(maxEntries = 2) { overflows++ }
        val receipts = (1..2).map { id ->
            val receipt = outbox.sendStaged(id, StagedText.frames(id, listOf(byteArrayOf(1))))
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(ByteArrayOutputStream()) }
            writer.cancelAndJoin()
            receipt
        }
        assertFalse(outbox.sendStaged(3, StagedText.frames(3, listOf(byteArrayOf(1)))).await())
        receipts.forEach { assertFalse(it.await()) }
        assertEquals(1, overflows)
    }
}
