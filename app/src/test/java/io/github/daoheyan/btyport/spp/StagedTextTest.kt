package io.github.daoheyan.btyport.spp

import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.StagedText
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StagedTextTest {
    @Test fun framesCarryCompleteBytesAndMatchingHash() {
        val chunks = SppTextChunks.split("中".repeat(5000), 4096)
        val frames = StagedText.frames(42, chunks)
        assertEquals(SppFrameType.TEXT_BEGIN, frames.first().type)
        assertEquals(SppFrameType.TEXT_COMMIT, frames.last().type)
        val begin = ByteBuffer.wrap(frames.first().payload)
        assertEquals(42, begin.int)
        val length = begin.int
        val expectedHash = begin.long
        val bytes = ByteArrayOutputStream()
        for (frame in frames.drop(1).dropLast(1)) {
            assertEquals(SppFrameType.TEXT_CHUNK, frame.type)
            val chunk = ByteBuffer.wrap(frame.payload)
            assertEquals(42, chunk.int)
            assertEquals(bytes.size(), chunk.int)
            bytes.write(frame.payload, 8, frame.payload.size - 8)
        }
        assertEquals(length, bytes.size())
        assertEquals(expectedHash, StagedText.hash(bytes.toByteArray()))
    }

    @Test fun resultIsMatchedById() = runBlocking {
        val outbox = SppOutbox()
        val id = 42
        val receipt = outbox.sendStaged(id, StagedText.frames(id, listOf("中文".toByteArray())))
        val output = ByteArrayOutputStream()
        val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(output) }
        val input = ByteArrayInputStream(output.toByteArray())
        assertEquals(listOf(SppFrameType.TEXT_BEGIN, SppFrameType.TEXT_CHUNK, SppFrameType.TEXT_COMMIT),
            List(3) { SppFrame.readFrom(input).type })
        assertFalse(receipt.isCompleted)
        outbox.onTextResult(ByteBuffer.allocate(5).putInt(43).put(0).array())
        assertFalse(receipt.isCompleted)
        outbox.onTextResult(ByteBuffer.allocate(5).putInt(id).put(0).array())
        assertTrue(receipt.await())
        outbox.close()
        writer.cancel()
    }

    @Test fun queuedCancellationSendsNoBegin() = runBlocking {
        val outbox = SppOutbox()
        val receipt = outbox.sendStaged(8, StagedText.frames(8, listOf("safe".toByteArray())))
        assertTrue(outbox.cancelText(receipt))
        val output = ByteArrayOutputStream()
        val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(output) }
        assertEquals(0, output.size())
        assertFalse(receipt.await())
        outbox.close()
        writer.cancel()
    }

    @Test fun cancellationDuringBeginSkipsCommit() = runBlocking {
        val outbox = SppOutbox()
        val receipt = outbox.sendStaged(9, StagedText.frames(9, listOf("a".repeat(5000).toByteArray())))
        val began = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val bytes = ByteArrayOutputStream()
        val output = object : OutputStream() {
            override fun write(value: Int) = bytes.write(value)
            override fun write(frame: ByteArray) {
                bytes.write(frame)
                if (frame[1] == SppFrameType.TEXT_BEGIN) {
                    began.countDown()
                    assertTrue(resume.await(5, TimeUnit.SECONDS))
                }
                if (frame[1] == SppFrameType.PING) drained.countDown()
            }
        }
        val writer = launch(Dispatchers.IO) { outbox.writeTo(output) }
        assertTrue(began.await(5, TimeUnit.SECONDS))
        assertTrue(outbox.cancelText(receipt))
        assertTrue(outbox.send(SppFrame(SppFrameType.PING, byteArrayOf())))
        resume.countDown()
        assertFalse(receipt.await())
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        val input = ByteArrayInputStream(bytes.toByteArray())
        assertEquals(SppFrameType.TEXT_BEGIN, SppFrame.readFrom(input).type)
        assertEquals(SppFrameType.PING, SppFrame.readFrom(input).type)
        assertEquals(0, input.available())
        outbox.close()
        writer.cancelAndJoin()
    }
}
