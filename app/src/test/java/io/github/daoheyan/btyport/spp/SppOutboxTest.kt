package io.github.daoheyan.btyport.spp

import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.StagedText
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SppOutboxTest {
    @Test fun blockedCommitDefersWriteCompletionAndProgressUntilFlushed() = runBlocking {
        var progressCount = 0
        val commitFlushed = CountDownLatch(1)
        val barrierFlushed = CountDownLatch(1)
        val outbox = SppOutbox(onOutboundProgress = {
            progressCount++
            if (progressCount == 3) commitFlushed.countDown()
            if (progressCount == 4) barrierFlushed.countDown()
        })
        val receipt = outbox.sendStaged(1, StagedText.frames(1, listOf("text".toByteArray())))
        val commit = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = launch(Dispatchers.IO) {
            outbox.writeTo(object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray) {
                    if (bytes[1] == SppFrameType.TEXT_COMMIT) {
                        commit.countDown()
                        check(release.await(2, TimeUnit.SECONDS))
                    }
                    super.write(bytes)
                }
            })
        }
        try {
            assertTrue(commit.await(2, TimeUnit.SECONDS))
            assertEquals(2, progressCount)
            release.countDown()
            assertTrue(commitFlushed.await(2, TimeUnit.SECONDS))
            assertEquals(3, progressCount)
            assertTrue(outbox.send(SppFrame(SppFrameType.PING, byteArrayOf())))
            assertTrue(outbox.send(SppFrame(SppFrameType.PONG, byteArrayOf())))
            assertTrue(outbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf())))
            assertTrue(barrierFlushed.await(2, TimeUnit.SECONDS))
            assertEquals("Heartbeat frames must not fake outbound link progress", 4, progressCount)
            assertFalse(receipt.isCompleted)
            outbox.onTextResult(byteArrayOf(0, 0, 0, 1, 0))
            assertTrue(receipt.await())
        } finally { release.countDown(); outbox.close(); writer.cancelAndJoin() }
    }
    @Test fun cancellationWhileCommitWriteIsBlockedIgnoresLateResultWithoutReplay() =
        verifyLateStagedResult(commitBlocked = true)

    @Test fun cancellationAfterCommitWasSentIgnoresLateResultWithoutReplay() =
        verifyLateStagedResult(commitBlocked = false)

    private fun verifyLateStagedResult(commitBlocked: Boolean) = runBlocking {
        val outbox = SppOutbox()
        val oldId = 701
        val nextId = 702
        val old = outbox.sendStaged(oldId, StagedText.frames(oldId, listOf("old".toByteArray())))
        // CONTROL is a FIFO barrier proving the old entry reached SENT when not blocking COMMIT.
        if (!commitBlocked) assertTrue(outbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf(99))))
        val boundary = CountDownLatch(1)
        val release = CountDownLatch(1)
        val nextCommit = CountDownLatch(1)
        val frames = java.util.concurrent.CopyOnWriteArrayList<SppFrame>()
        val output = object : OutputStream() {
            override fun write(value: Int) = error("Expected frame writes")
            override fun write(bytes: ByteArray) {
                val frame = SppFrame.readFrom(ByteArrayInputStream(bytes))
                frames.add(frame)
                val isCommit = frame.type == SppFrameType.TEXT_COMMIT
                val id = if (isCommit) java.nio.ByteBuffer.wrap(frame.payload).int else null
                if ((commitBlocked && id == oldId) || (!commitBlocked && frame.type == SppFrameType.CONTROL)) {
                    boundary.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                }
                if (id == nextId) nextCommit.countDown()
            }
        }
        val writer = async(Dispatchers.IO) { outbox.writeTo(output) }
        fun result(id: Int) = java.nio.ByteBuffer.allocate(5).putInt(id).put(0.toByte()).array()
        try {
            assertTrue(boundary.await(5, TimeUnit.SECONDS))
            assertTrue(outbox.cancelText(old))
            assertFalse(old.await())
            val next = outbox.sendStaged(nextId, StagedText.frames(nextId, listOf("fresh".toByteArray())))
            outbox.onTextResult(result(oldId))
            assertFalse("A late old result cannot confirm a new transaction", next.isCompleted)
            release.countDown()
            assertTrue(nextCommit.await(5, TimeUnit.SECONDS))
            outbox.onTextResult(result(oldId))
            assertFalse(next.isCompleted)
            outbox.onTextResult(result(nextId))
            assertTrue(next.await())
            val commits = frames.filter { it.type == SppFrameType.TEXT_COMMIT }
                .map { java.nio.ByteBuffer.wrap(it.payload).int }
            assertEquals(listOf(oldId, nextId), commits)
            assertFalse("Cancellation cannot be turned into success by a late result", old.await())
        } finally {
            release.countDown()
            outbox.close()
            writer.await()
        }
    }

    @Test fun idleWriterWakesWithoutLosingConflatedEntries() = runBlocking {
        val outbox = SppOutbox()
        val types = mutableListOf<Byte>()
        val laterHeartbeat = CompletableDeferred<Unit>()
        val output = object : OutputStream() {
            override fun write(value: Int) = error("Expected frame writes")
            override fun write(frame: ByteArray) {
                types.add(frame[1])
                if (frame[1] == SppFrameType.TEXT_COMMIT) outbox.onTextResult(byteArrayOf(0, 0, 0, 4, 0))
                if (frame[1] == SppFrameType.PING) laterHeartbeat.complete(Unit)
            }
        }
        // Start with an empty queue so the writer must suspend for its first wakeup.
        val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(output) }
        try {
            assertTrue(outbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf(1))))
            val receipt = outbox.sendStaged(4, StagedText.frames(4, listOf("中文".toByteArray())))
            assertTrue(withTimeout(5_000) { receipt.await() })
            val text = listOf(SppFrameType.TEXT_BEGIN, SppFrameType.TEXT_CHUNK, SppFrameType.TEXT_COMMIT)
            assertEquals(listOf(SppFrameType.CONTROL) + text, types)
            assertTrue(outbox.send(SppFrame(SppFrameType.PING, byteArrayOf())))
            withTimeout(5_000) { laterHeartbeat.await() }
            assertEquals(listOf(SppFrameType.CONTROL) + text + SppFrameType.PING, types)
        } finally {
            outbox.close()
            writer.cancelAndJoin()
        }
    }

    @Test fun blockedWriterKeepsDragOrderAcrossCancelledStagedText() = runBlocking {
        // Exercise a long FIFO independently of the production saturation policy.
        val outbox = SppOutbox(maxEntries = 4096)
        val blocked = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val bytes = ByteArrayOutputStream()
        val output = object : OutputStream() {
            override fun write(value: Int) = error("Expected frame writes")
            override fun write(frame: ByteArray) {
                bytes.write(frame)
                if (frame[1] == SppFrameType.CONTROL && frame[5] == 1.toByte()) {
                    blocked.countDown()
                    assertTrue(unblock.await(5, TimeUnit.SECONDS))
                }
                if (frame[1] == SppFrameType.CONTROL && frame[5] == 2.toByte()) drained.countDown()
            }
        }
        assertTrue(outbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf(1))))
        val writer = launch(Dispatchers.IO) { outbox.writeTo(output) }
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            val packets = (0..2501).map { index -> TouchPacket().apply {
                timestamp = index
                contacts.add(when (index) {
                    0 -> TouchPacket.Contact(0, 5, 1, 0, 0)
                    2501 -> TouchPacket.Contact(0, 5, 0, 0, 0)
                    else -> TouchPacket.Contact(0, 4, 10, 0, 0)
                })
            }.toByteArray() }
            packets.forEachIndexed { index, packet ->
                assertTrue(outbox.send(SppFrame(SppFrameType.TOUCH, packet)))
                if (index == 1000) {
                    val staged = outbox.sendStaged(23, StagedText.frames(23, listOf("撤回".toByteArray())))
                    assertTrue(outbox.cancelText(staged))
                    assertFalse(staged.await())
                }
            }
            assertTrue(outbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf(2))))
            unblock.countDown()
            assertTrue(drained.await(5, TimeUnit.SECONDS))
            val input = ByteArrayInputStream(bytes.toByteArray())
            assertEquals(SppFrameType.CONTROL, SppFrame.readFrom(input).type)
            packets.forEach { expected ->
                val frame = SppFrame.readFrom(input)
                assertEquals(SppFrameType.TOUCH, frame.type)
                assertArrayEquals(expected, frame.payload)
            }
            assertEquals(SppFrameType.CONTROL, SppFrame.readFrom(input).type)
            assertEquals(0, input.available())
        } finally {
            unblock.countDown()
            outbox.close()
            writer.cancelAndJoin()
        }
    }

    @Test fun stagedCancellationDuringWriteSkipsCommitAndKeepsLaterHeartbeat() = runBlocking {
        val outbox = SppOutbox()
        val receipt = outbox.sendStaged(7, StagedText.frames(7, listOf("中文".toByteArray())))
        val blocked = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val bytes = ByteArrayOutputStream()
        val output = object : OutputStream() {
            override fun write(value: Int) = error("Expected frame writes")
            override fun write(frame: ByteArray) {
                bytes.write(frame)
                if (frame[1] == SppFrameType.TEXT_BEGIN) {
                    blocked.countDown()
                    assertTrue(unblock.await(5, TimeUnit.SECONDS))
                }
                if (frame[1] == SppFrameType.PING) drained.countDown()
            }
        }
        val writer = launch(Dispatchers.IO) { outbox.writeTo(output) }
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            assertTrue(outbox.cancelText(receipt))
            assertFalse(receipt.await())
            assertTrue(outbox.send(SppFrame(SppFrameType.PING, byteArrayOf())))
            unblock.countDown()
            assertTrue(drained.await(5, TimeUnit.SECONDS))
            val input = ByteArrayInputStream(bytes.toByteArray())
            assertEquals(SppFrameType.TEXT_BEGIN, SppFrame.readFrom(input).type)
            assertEquals(SppFrameType.PING, SppFrame.readFrom(input).type)
            assertEquals(0, input.available())
        } finally {
            unblock.countDown()
            outbox.close()
            writer.cancelAndJoin()
        }
    }

    @Test fun closeWhileWriterBlockedFailsReceiptsAndStopsRemainingFrames() = runBlocking {
        val outbox = SppOutbox()
        val inFlight = outbox.sendStaged(8, StagedText.frames(8, listOf("started".toByteArray())))
        val blocked = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val bytes = ByteArrayOutputStream()
        val output = object : OutputStream() {
            override fun write(value: Int) = error("Expected frame writes")
            override fun write(frame: ByteArray) {
                bytes.write(frame)
                blocked.countDown()
                assertTrue(unblock.await(5, TimeUnit.SECONDS))
            }
        }
        val writer = launch(Dispatchers.IO) { outbox.writeTo(output) }
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            val queued = outbox.sendStaged(10, StagedText.frames(10, listOf("queued".toByteArray())))
            val staged = outbox.sendStaged(9, StagedText.frames(9, listOf("staged".toByteArray())))
            outbox.close()
            assertFalse(inFlight.await())
            assertFalse(queued.await())
            assertFalse(staged.await())
            assertFalse(outbox.send(SppFrame(SppFrameType.PING, byteArrayOf())))
            unblock.countDown()
            withTimeout(5_000) { writer.join() }
            val input = ByteArrayInputStream(bytes.toByteArray())
            assertEquals(SppFrameType.TEXT_BEGIN, SppFrame.readFrom(input).type)
            assertEquals(0, input.available())
        } finally {
            unblock.countDown()
            outbox.close()
            writer.cancelAndJoin()
        }
    }

    @Test fun backloggedMovesAndButtonReleaseKeepTheirOrder() = runBlocking {
        val outbox = SppOutbox(maxEntries = 1024)
        val packets = (0 until 1000).map { i ->
            TouchPacket().apply {
                contacts.add(TouchPacket.Contact(0, if (i == 999) 5 else 4, 10, 0, 1))
            }.toByteArray()
        }
        packets.forEach { assertTrue(outbox.send(SppFrame(SppFrameType.TOUCH, it))) }
        val output = ByteArrayOutputStream()
        val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(output) }
        val input = ByteArrayInputStream(output.toByteArray())
        packets.forEach { assertArrayEquals(it, SppFrame.readFrom(input).payload) }
        assertEquals(0, input.available())
        outbox.close()
        writer.cancelAndJoin()
    }

    @Test fun disconnectFailsBothQueuedAndInFlightReceipts() = runBlocking {
        val outbox = SppOutbox()
        fun staged(id: Int) = outbox.sendStaged(id, StagedText.frames(id, listOf(byteArrayOf(id.toByte()))))
        val inFlight = staged(1)
        val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(ByteArrayOutputStream()) }
        val queued = staged(2)
        outbox.close()
        assertFalse(inFlight.await())
        assertFalse(queued.await())
        assertFalse(staged(3).await())
        outbox.onTextResult(byteArrayOf(0, 0, 0, 1, 0)) // A late result must not turn a failed receipt into success.
        assertFalse(inFlight.await())
        writer.cancelAndJoin()
    }

    @Test fun immediateResultDuringCommitWriteIsNotLost() = runBlocking {
        val outbox = SppOutbox()
        val receipt = outbox.sendStaged(1, StagedText.frames(1, listOf(byteArrayOf(1))))
        val output = object : OutputStream() {
            override fun write(b: Int) = error("Expected frame writes")
            override fun write(bytes: ByteArray) {
                if (bytes[1] == SppFrameType.TEXT_COMMIT) outbox.onTextResult(byteArrayOf(0, 0, 0, 1, 0))
            }
        }
        val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(output) }
        assertTrue(receipt.await())
        outbox.close()
        writer.cancelAndJoin()
    }

    @Test fun failedWriteDoesNotConfirmText() = runBlocking {
        val outbox = SppOutbox()
        val receipt = outbox.sendStaged(1, StagedText.frames(1, listOf(byteArrayOf(1))))
        try {
            outbox.writeTo(object : OutputStream() {
                override fun write(b: Int) { throw IOException("disconnected") }
            })
            fail("Expected write failure")
        } catch (_: IOException) {
            outbox.close()
        }
        assertFalse(receipt.await())
    }

    @Test fun cancelledQueuedTextIsSkippedWithoutDroppingLaterHeartbeat() = runBlocking {
        val outbox = SppOutbox()
        val receipt = outbox.sendStaged(1, StagedText.frames(1, listOf("cancelled".toByteArray())))
        assertTrue(outbox.cancelText(receipt))
        assertFalse(receipt.await())
        assertTrue(outbox.send(SppFrame(SppFrameType.PING, byteArrayOf())))

        val output = ByteArrayOutputStream()
        val writer = launch(start = CoroutineStart.UNDISPATCHED) { outbox.writeTo(output) }
        val input = ByteArrayInputStream(output.toByteArray())
        assertEquals(SppFrameType.PING, SppFrame.readFrom(input).type)
        assertEquals(0, input.available())
        outbox.close()
        writer.cancelAndJoin()
    }

    @Test fun textAndKeyActionReceiptsDoNotCollideOnIdenticalIds() = runBlocking {
        val outbox = SppOutbox()
        val textReceipt = outbox.sendStaged(7, StagedText.frames(7, listOf("hi".toByteArray())))
        val keyFrame = SppFrame(
            SppFrameType.KEY_ACTION,
            io.github.daoheyan.btyport.protocol.SppProtocol.keyActionPayload(
                7,
                io.github.daoheyan.btyport.protocol.SppProtocol.KEY_ACTION_BACKSPACE,
                2,
            ),
        )
        val keyReceipt = outbox.sendKeyAction(7, keyFrame)

        outbox.onKeyActionResult(io.github.daoheyan.btyport.protocol.SppProtocol.keyActionResult(7, 0))
        assertTrue(keyReceipt.await())
        assertFalse(textReceipt.isCompleted)

        outbox.onTextResult(io.github.daoheyan.btyport.protocol.SppProtocol.textResult(7, 0))
        assertTrue(textReceipt.await())
        outbox.close()
    }

    @Test fun pingCutsAheadBetweenStagedTextFrames() = runBlocking {
        val outbox = SppOutbox()
        val stagedFrames = StagedText.frames(42, listOf("a".toByteArray(), "b".toByteArray(), "c".toByteArray()))
        val receipt = outbox.sendStaged(42, stagedFrames)
        val firstChunkWritten = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val commitWritten = CountDownLatch(1)
        val types = java.util.concurrent.CopyOnWriteArrayList<Byte>()
        val output = object : OutputStream() {
            override fun write(b: Int) = error("Expected frame writes")
            override fun write(bytes: ByteArray) {
                val type = bytes[1]
                types.add(type)
                if (type == SppFrameType.TEXT_CHUNK && types.count { it == SppFrameType.TEXT_CHUNK } == 1) {
                    firstChunkWritten.countDown()
                    assertTrue(unblock.await(5, TimeUnit.SECONDS))
                }
                if (type == SppFrameType.TEXT_COMMIT) commitWritten.countDown()
            }
        }
        val writer = launch(Dispatchers.IO) { outbox.writeTo(output) }
        try {
            assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))
            assertTrue(outbox.send(SppFrame(SppFrameType.PING, byteArrayOf())))
            unblock.countDown()
            assertTrue(commitWritten.await(5, TimeUnit.SECONDS))
            val pingIndex = types.indexOf(SppFrameType.PING)
            val commitIndex = types.indexOf(SppFrameType.TEXT_COMMIT)
            assertTrue("Expected PING to be written before TEXT_COMMIT, got $types",
                pingIndex in 0 until commitIndex)
            outbox.onTextResult(io.github.daoheyan.btyport.protocol.SppProtocol.textResult(42, 0))
            assertTrue(receipt.await())
        } finally {
            unblock.countDown()
            outbox.close()
            writer.cancelAndJoin()
        }
    }
}
