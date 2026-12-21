package io.github.daoheyan.btyport.spp

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.StagedText
import io.github.daoheyan.btyport.state.SppPhase
import io.github.daoheyan.btyport.state.SppSessionId
import io.github.daoheyan.btyport.state.SppStatusEvent
import io.github.daoheyan.btyport.state.SppStatusReason
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.io.InputStream
import java.util.concurrent.LinkedBlockingQueue

class SppControllerTest {
    @Test fun hidWaitsForReadyAndActualObservationAndCancellationRetiresOnlyItsOwner() = runBlocking {
        val socket = RecordingSocket().also { sockets.add(it); it.autoWelcome = false }
        SppController.connect(BluetoothDevice("edit-keys", socket))
        assertEquals(SppFrameType.HELLO, socket.frames.poll(5, TimeUnit.SECONDS)?.type)
        socket.receiveFrame(SppFrameType.WELCOME.toInt(), byteArrayOf(1, 0, 0x08, 0x21, 0x40, 0))
        awaitConnected()
        val destination = checkNotNull(SppController.captureEditKeyDestination("edit-keys"))
        val request = checkNotNull(
            SppController.captureKeyActionRequest(destination, io.github.daoheyan.btyport.protocol.SppProtocol.KEY_ACTION_BACKSPACE, 2),
        )
        val sending = async(start = CoroutineStart.UNDISPATCHED) { SppController.sendKeyAction(request) }
        val actionFrame = checkNotNull(socket.frames.poll(5, TimeUnit.SECONDS))
        assertEquals(SppFrameType.KEY_ACTION, actionFrame.type)
        val id = actionFrame.payload.copyOfRange(0, 4)
        assertFalse(sending.isCompleted)
        socket.receiveFrame(SppFrameType.PONG.toInt(), byteArrayOf())
        assertFalse(sending.isCompleted)
        socket.receiveFrame(SppFrameType.KEY_ACTION_RESULT.toInt(), id + byteArrayOf(0))
        assertEquals(SppDeliveryResult.DELIVERED, withTimeout(2000) { sending.await() })

        val enterRequest = checkNotNull(
            SppController.captureKeyActionRequest(destination, io.github.daoheyan.btyport.protocol.SppProtocol.KEY_ACTION_ENTER, 1),
        )
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { SppController.sendKeyAction(enterRequest) }
        assertEquals(SppFrameType.KEY_ACTION, socket.frames.poll(5, TimeUnit.SECONDS)?.type)
        cancelled.cancelAndJoin()
        assertFalse(SppController.isConnected())
    }
    @Test fun mediaControlsRequireMatchingReadyPeerAndDeclaredCapability() {
        for ((bitmap, expected) in listOf(0x1ef to true, 0x2f to false, 0x121 to true)) {
            val socket = RecordingSocket().also { sockets.add(it); it.autoWelcome = false }
            val address = "media-$bitmap"
            SppController.connect(BluetoothDevice(address, socket))
            assertEquals(SppFrameType.HELLO, socket.frames.poll(5, TimeUnit.SECONDS)?.type)
            socket.receiveFrame(SppFrameType.WELCOME.toInt(), byteArrayOf(1, 0,
                (bitmap shr 8).toByte(), bitmap.toByte(), 0x40, 0))
            awaitConnected()
            assertFalse(SppController.sendMediaKey("wrong-peer", "volume_up"))
            val captured = SppController.captureMediaDestination(address)
            assertEquals(expected, captured != null)
            if (captured != null) {
                assertFalse(SppController.sendMediaKey(address, "volume_up", captured.copy(generation = captured.generation - 1)))
            }
            assertEquals(expected, SppController.sendMediaKey(address, "volume_up"))
            if (expected) {
                val control = checkNotNull(socket.frames.poll(5, TimeUnit.SECONDS))
                assertEquals(SppFrameType.CONTROL, control.type)
                assertEquals("media_key:volume_up", String(control.payload, Charsets.UTF_8))
            } else assertNull(socket.frames.poll(50, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun negotiatedContentRefusalKeepsOriginalTransport() = runBlocking {
        val socket = RecordingSocket().also { sockets.add(it); it.autoWelcome = false }
        SppController.connect(BluetoothDevice("definite-refusal", socket))
        assertEquals(SppFrameType.HELLO, socket.frames.poll(5, TimeUnit.SECONDS)?.type)
        socket.receiveFrame(SppFrameType.WELCOME.toInt(), byteArrayOf(1, 0, 0, 0xe1.toByte(), 0x40, 0))
        awaitConnected()
        for ((content, status) in listOf("A\tB" to 1.toByte(), "fresh中🙂" to 0.toByte())) {
            val request = checkNotNull(SppController.captureTextRequest(content))
            assertTrue(request.definiteRejection)
            val text = async(start = CoroutineStart.UNDISPATCHED) { SppController.sendText(request, 5000) }
            try {
                val begin = checkNotNull(socket.frames.poll(5, TimeUnit.SECONDS))
                assertEquals(SppFrameType.TEXT_BEGIN, begin.type)
                assertEquals(SppFrameType.TEXT_CHUNK, socket.frames.poll(5, TimeUnit.SECONDS)?.type)
                assertEquals(SppFrameType.TEXT_COMMIT, socket.frames.poll(5, TimeUnit.SECONDS)?.type)
                socket.receiveFrame(SppFrameType.TEXT_RESULT.toInt(), begin.payload.copyOfRange(0, 4) + byteArrayOf(status))
                val expected = if (status == 0.toByte()) SppDeliveryResult.DELIVERED else SppDeliveryResult.REJECTED_BEFORE_INJECTION
                assertEquals(expected, withTimeout(2000) { text.await() })
                assertTrue(SppController.isConnected())
                assertSame(request.sessionOutbox, checkNotNull(SppController.captureTextRequest("owner")).sessionOutbox)
            } finally { text.cancelAndJoin() }
        }
    }

    @Test fun shortStagedTextKeepsHeartbeatAndPongCannotConfirmItsReceipt() = runBlocking {
        val socket = RecordingSocket().also { sockets.add(it); it.autoWelcome = false }
        SppController.connect(BluetoothDevice("responsive", socket))
        val hello = checkNotNull(socket.frames.poll(5, TimeUnit.SECONDS))
        assertEquals(SppFrameType.HELLO, hello.type)
        assertArrayEquals(byteArrayOf(1, 0, 0), hello.payload)
        socket.receiveFrame(SppFrameType.WELCOME.toInt(), byteArrayOf(1, 0, 0, 0x61, 0x40, 0))
        awaitConnected()
        val request = checkNotNull(SppController.captureTextRequest("short"))
        assertEquals(1, request.chunks.size)
        val text = async(start = CoroutineStart.UNDISPATCHED) { SppController.sendText(request, 30_000) }
        try {
            val begin = checkNotNull(socket.frames.poll(5, TimeUnit.SECONDS))
            assertEquals(SppFrameType.TEXT_BEGIN, begin.type)
            assertEquals(SppFrameType.TEXT_CHUNK, socket.frames.poll(5, TimeUnit.SECONDS)?.type)
            assertEquals(SppFrameType.TEXT_COMMIT, socket.frames.poll(5, TimeUnit.SECONDS)?.type)
            assertEquals("Heartbeat must continue while staged receipt is pending", SppFrameType.PING,
                socket.frames.poll(5, TimeUnit.SECONDS)?.type)
            socket.receiveFrame(SppFrameType.PONG.toInt(), byteArrayOf())
            assertFalse(text.isCompleted)
            socket.receiveFrame(SppFrameType.TEXT_RESULT.toInt(), begin.payload.copyOfRange(0, 4) + byteArrayOf(0))
            assertEquals(SppDeliveryResult.DELIVERED, withTimeout(2000) { text.await() })
            assertTrue(SppController.isConnected())
        } finally { text.cancelAndJoin() }
    }

    @Test fun slowOutboundChunkProgressDefersTimeoutWithinGraceLimit() = runBlocking {
        val written = java.util.concurrent.LinkedBlockingQueue<SppFrame>()
        val incoming = java.util.concurrent.LinkedBlockingQueue<Int>()
        val socket = object : BluetoothSocket() {
            init { autoWelcome = false }
            private fun enqueueFrame(type: Int, payload: ByteArray) {
                for (b in SppFrame(type.toByte(), payload).toBytes()) incoming.offer(b.toInt() and 0xff)
            }
            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int {
                    val value = incoming.poll(30, TimeUnit.SECONDS) ?: throw java.io.IOException("Test read timed out")
                    if (value < 0) throw java.io.IOException("Socket closed")
                    return value
                }
            }
            override fun getOutputStream(): OutputStream {
                val base = super.getOutputStream()
                return object : OutputStream() {
                    override fun write(value: Int) = base.write(value)
                    override fun write(bytes: ByteArray) {
                        val frame = SppFrame.readFrom(ByteArrayInputStream(bytes))
                        if (frame.type == SppFrameType.TEXT_CHUNK) Thread.sleep(1_800)
                        written.add(frame)
                        base.write(bytes)
                    }
                }
            }
            override fun close() {
                incoming.offer(-1)
                super.close()
            }
            fun deliver(type: Int, payload: ByteArray) = enqueueFrame(type, payload)
        }.also { sockets.add(it) }
        SppController.connect(BluetoothDevice("slow-upload", socket))
        assertEquals(SppFrameType.HELLO, written.poll(5, TimeUnit.SECONDS)?.type)
        socket.deliver(SppFrameType.WELCOME.toInt(), byteArrayOf(1, 0, 0, 0x61, 0, 24))
        awaitConnected()
        val request = checkNotNull(SppController.captureTextRequest("abcdefgh".repeat(14)))
        assertTrue(request.chunks.size >= 7)
        val text = async(start = CoroutineStart.UNDISPATCHED) { SppController.sendText(request, 60_000) }
        try {
            var beginId: ByteArray? = null
            while (true) {
                val frame = checkNotNull(written.poll(10, TimeUnit.SECONDS))
                if (frame.type == SppFrameType.TEXT_BEGIN) beginId = frame.payload.copyOfRange(0, 4)
                if (frame.type == SppFrameType.TEXT_COMMIT) break
            }
            assertTrue(SppController.isConnected())
            socket.deliver(SppFrameType.TEXT_RESULT.toInt(), checkNotNull(beginId) + byteArrayOf(0))
            assertEquals(SppDeliveryResult.DELIVERED, withTimeout(2_000) { text.await() })
            var sawPing = false
            while (!sawPing) {
                if (checkNotNull(written.poll(5, TimeUnit.SECONDS)).type == SppFrameType.PING) sawPing = true
            }
            assertTrue(sawPing)
        } finally { text.cancelAndJoin() }
    }

    @Test fun continuousOutboundProgressWithoutInboundFramesEventuallyTimesOut() = runBlocking {
        val incoming = java.util.concurrent.LinkedBlockingQueue<Int>()
        val writtenPings = java.util.concurrent.atomic.AtomicInteger(0)
        val socket = object : BluetoothSocket() {
            init { autoWelcome = false }
            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int {
                    val value = incoming.poll(40, TimeUnit.SECONDS) ?: throw java.io.IOException("Test read timed out")
                    if (value < 0) throw java.io.IOException("Socket closed")
                    return value
                }
            }
            override fun getOutputStream(): OutputStream {
                val base = super.getOutputStream()
                return object : OutputStream() {
                    override fun write(value: Int) = base.write(value)
                    override fun write(bytes: ByteArray) {
                        val frame = SppFrame.readFrom(ByteArrayInputStream(bytes))
                        if (frame.type == SppFrameType.PING) writtenPings.incrementAndGet()
                        base.write(bytes)
                    }
                }
            }
            override fun close() {
                incoming.offer(-1)
                super.close()
            }
            fun deliver(type: Int, payload: ByteArray) {
                for (b in SppFrame(type.toByte(), payload).toBytes()) incoming.offer(b.toInt() and 0xff)
            }
        }.also { sockets.add(it) }
        SppController.connect(BluetoothDevice("hung-peer-touch", socket))
        socket.deliver(SppFrameType.WELCOME.toInt(), byteArrayOf(1, 0, 0, 0x63, 0x40, 0))
        awaitConnected()
        val owner = checkNotNull(SppController.captureTouchDestination("hung-peer-touch"))
        val feeder = async {
            while (SppController.isConnected()) {
                SppController.sendTouch(touchPayload(1), owner)
                kotlinx.coroutines.delay(500)
            }
        }
        try {
            assertTrue(
                "Continuous outbound writes without inbound frames must still expire after bounded grace",
                disconnectedEvents.tryAcquire(32, TimeUnit.SECONDS),
            )
            assertEquals(SppStatusReason.HEARTBEAT_TIMEOUT, events.last().reason)
            assertFalse(SppController.isConnected())
            assertTrue("PING probe must keep firing even while outbound traffic is continuous", writtenPings.get() >= 3)
        } finally {
            feeder.cancelAndJoin()
        }
    }
    private fun touchPayload(x: Int) = TouchPacket().apply {
        contacts.add(TouchPacket.Contact(0, 4, x.toShort(), 0, 0))
    }.toByteArray()
    @Test fun unknownMajorNeverAnnouncesReadiness() {
        val pending = socket().apply { autoWelcome = false }
        SppController.connect(BluetoothDevice("unknown-major", pending))
        await(pending.helloWritten)
        pending.receiveFrame(0x08, byteArrayOf(99, 0, 0, 1))
        assertTrue(disconnectedEvents.tryAcquire(5, TimeUnit.SECONDS))
        assertFalse(SppController.isConnected())
        assertEquals(0, statuses.count { it })
    }

    @Test fun peerBelowBaselineNeverAnnouncesReadiness() {
        val pending = socket().apply { autoWelcome = false }
        SppController.connect(BluetoothDevice("below-baseline", pending))
        await(pending.helloWritten)
        pending.receiveFrame(0x08, byteArrayOf(1, 0, 0, 0x0f)) // Text and touch, but no staged text.
        assertTrue(disconnectedEvents.tryAcquire(5, TimeUnit.SECONDS))
        assertFalse(SppController.isConnected())
        assertEquals(0, statuses.count { it })
    }

    @Test fun tinyPeersCannotReceiveTextWhenStagedBeginCannotFit() {
        for (limit in 9..16) {
            val current = RecordingSocket().also { sockets.add(it); it.autoWelcome = false }
            SppController.connect(BluetoothDevice("small-staged-$limit", current))
            await(current.helloWritten)
            current.receiveFrame(0x08, byteArrayOf(1, 0, 0, 0x21, 0, limit.toByte()))
            awaitConnected()
            for (text in listOf("中".repeat(10), "😀".repeat(6), "ok")) {
                val request = SppController.captureTextRequest(text)
                if (limit < 16) { assertNull(request); continue }
                assertTrue(checkNotNull(request).chunks.all { it.size <= limit - 8 })
                assertEquals(text, String(request.chunks.fold(ByteArray(0)) { all, chunk -> all + chunk }, Charsets.UTF_8))
            }
            assertTrue(SppController.isConnected())
        }
    }

    @Test fun outboxOverflowClosesBlockedSocketFailsReceiptsAndCannotAffectReplacement() = runBlocking {
        val blocked = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val oldSocket = object : BluetoothSocket() {
            @Volatile var stall = false
            override fun getOutputStream(): OutputStream {
                val output = super.getOutputStream()
                return object : OutputStream() {
                    override fun write(value: Int) = output.write(value)
                    override fun write(bytes: ByteArray) {
                        if (stall) {
                            blocked.countDown()
                            assertTrue(unblock.await(5, TimeUnit.SECONDS))
                            throw java.io.IOException("Closed blocked transport")
                        }
                        output.write(bytes)
                    }
                }
            }
            override fun close() { unblock.countDown(); super.close() }
        }.also { sockets.add(it) }
        try {
            SppController.connect(BluetoothDevice("capacity", oldSocket))
            awaitConnected()
            val owner = checkNotNull(SppController.captureTouchDestination("capacity"))
            val outbox = checkNotNull(SppController.captureTextRequest("pending")).sessionOutbox
            oldSocket.stall = true
            assertTrue(SppController.sendTouch(touchPayload(1), owner))
            await(blocked)
            val receipt = outbox.sendStaged(1, StagedText.frames(1, listOf(byteArrayOf(1))))
            repeat(SppOutbox.MAX_ENTRIES - 2) {
                assertTrue(SppController.sendTouch(touchPayload(1), owner))
            }
            assertFalse(SppController.sendTouch(touchPayload(0), owner))
            assertFalse(receipt.await())
            await(oldSocket.closeStarted)
            assertFalse(SppController.isConnected())
            assertEquals(SppStatusReason.OUTBOX_FULL, events.last().reason)
            assertFalse(SppController.sendTouch(touchPayload(1), owner))

            val fresh = RecordingSocket().also { sockets.add(it) }
            SppController.connect(BluetoothDevice("capacity", fresh))
            awaitConnected()
            val current = checkNotNull(SppController.captureTouchDestination("capacity"))
            // Model an old overflow notification arriving after a new session became ready.
            val notify = outbox.javaClass.getDeclaredField("onOverflow").run {
                isAccessible = true
                @Suppress("UNCHECKED_CAST")
                get(outbox) as () -> Unit
            }
            notify()
            assertTrue(SppController.isConnected())
            assertTrue(SppController.sendTouch(touchPayload(2), current))
            assertTrue(SppController.sendControl("barrier", "fresh"))
            assertArrayEquals(touchPayload(2), fresh.touchesBeforeBarrier().single().payload)
            assertEquals(1, events.count { it.reason == SppStatusReason.OUTBOX_FULL })
        } finally { unblock.countDown() }
    }

    private class RecordingSocket : BluetoothSocket() {
        val frames = LinkedBlockingQueue<SppFrame>()
        override fun getOutputStream(): OutputStream {
            val output = super.getOutputStream()
            return object : OutputStream() {
                override fun write(value: Int) = output.write(value)
                override fun write(bytes: ByteArray) {
                    output.write(bytes)
                    frames.add(SppFrame.readFrom(ByteArrayInputStream(bytes)))
                }
            }
        }
        fun touchesBeforeBarrier(): List<SppFrame> {
            val touches = mutableListOf<SppFrame>()
            while (true) {
                val frame = checkNotNull(frames.poll(5, TimeUnit.SECONDS)) { "Writer did not reach the FIFO barrier" }
                if (frame.type == SppFrameType.CONTROL) return touches
                if (frame.type == SppFrameType.TOUCH) touches.add(frame)
            }
        }
    }

    private val sockets = mutableListOf<BluetoothSocket>()
    private val statuses = CopyOnWriteArrayList<Boolean>()
    private val events = CopyOnWriteArrayList<SppStatusEvent>()
    private val connectedEvents = Semaphore(0)
    private val disconnectedEvents = Semaphore(0)

    @Before fun setup() {
        SppController.setStatusListener { event ->
            events.add(event)
            statuses.add(event.connected)
            if (event.connected) connectedEvents.release()
            else disconnectedEvents.release()
        }
    }

    @After fun cleanup() {
        sockets.forEach { it.allowInput.countDown(); it.allowClose.countDown() }
        SppController.setStatusListener(null)
        val closed = CountDownLatch(1)
        SppController.disconnectWithResult { closed.countDown() }
        assertTrue("Timed out waiting for SPP cleanup", closed.await(5, TimeUnit.SECONDS))
        awaitNotificationsQuiescent()
    }

    @Test fun disconnectWaitsForSocketStillBeingCreatedAndItsSlowClose() {
        val entered = CountDownLatch(1)
        val allowCreation = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val old = socket().apply { blockClose = true }
        val device = object : BluetoothDevice("creating", old) {
            override fun createRfcommSocketToServiceRecord(uuid: java.util.UUID): BluetoothSocket {
                entered.countDown()
                assertTrue(allowCreation.await(5, TimeUnit.SECONDS))
                return old
            }
        }
        try {
            SppController.connect(device)
            await(entered)
            SppController.disconnectWithResult { clean ->
                assertTrue(clean)
                completed.countDown()
            }
            assertEquals("Socket creation is still outstanding", 1L, completed.count)
            allowCreation.countDown()
            await(old.closeStarted)
            assertEquals("Creation returned, but close has not finished", 1L, completed.count)
            old.allowClose.countDown()
            await(completed)
            assertEquals(SppPhase.IDLE, SppController.connectionState.value.phase)
            assertTrue(events.isEmpty())
        } finally {
            allowCreation.countDown()
            old.allowClose.countDown()
        }
    }

    @Test fun lateSocketCreationCannotAffectSameAddressReplacementAndCloseFailureIsReported() {
        val entered = CountDownLatch(1)
        val allowCreation = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val old = socket().apply { blockClose = true; failClose = true }
        val device = object : BluetoothDevice("same-creating", old) {
            override fun createRfcommSocketToServiceRecord(uuid: java.util.UUID): BluetoothSocket {
                entered.countDown()
                assertTrue(allowCreation.await(5, TimeUnit.SECONDS))
                return old
            }
        }
        try {
            SppController.connect(device)
            await(entered)
            SppController.disconnectWithResult { clean ->
                assertFalse("Late socket close failed; cleanup cannot report success", clean)
                completed.countDown()
            }
            SppController.connect(BluetoothDevice(device.address, socket()))
            awaitConnected()
            allowCreation.countDown()
            await(old.closeStarted)
            assertTrue((SppController.readyCapabilities(device.address) != null))
            assertTrue(SppController.sendControl("test", "replacement"))
            assertEquals(1L, completed.count)
            old.allowClose.countDown()
            await(completed)
            assertTrue("Old cleanup must preserve the replacement", (SppController.readyCapabilities(device.address) != null))
            assertEquals(listOf(SppStatusReason.CONNECTED), events.map { it.reason })
        } finally {
            allowCreation.countDown()
            old.allowClose.countDown()
        }
    }

    @Test fun cancelledConnectClosesItsSocketWithoutPublishingFailureOrRetrying() = runBlocking {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val cancelled = object : BluetoothSocket() {
            override fun connect() {
                entered.countDown()
                assertTrue(proceed.await(5, TimeUnit.SECONDS))
                throw CancellationException("Connect cancelled")
            }
        }.also { sockets.add(it) }
        val device = BluetoothDevice("cancelled-connect", cancelled)
        try {
            SppController.connect(device)
            await(entered)
            val connection = connectionJob()
            proceed.countDown()
            withTimeout(5_000) { connection.join() }
            assertTrue(connection.isCancelled)
            await(cancelled.closeStarted)
            assertTrue("Cancellation must not become CONNECT_FAILED", events.isEmpty())
            assertEquals(1, device.connectionAttempts.get())
            assertEquals(SppPhase.CONNECTING, SppController.connectionState.value.phase)

            SppController.connect(BluetoothDevice("cancelled-connect", socket()))
            awaitConnected()
            assertTrue(SppController.sendControl("test", "fresh"))
        } finally { proceed.countDown() }
    }

    @Test fun cancelledReaderDoesNotPublishReadFailureOrScheduleRetry() = runBlocking {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val cancelled = object : BluetoothSocket() {
            override fun getInputStream(): InputStream {
                val welcome = ByteArrayInputStream(SppFrame(SppFrameType.WELCOME, byteArrayOf(1, 0, 0, 0x21)).toBytes())
                return object : InputStream() {
                    override fun read(): Int {
                        if (welcome.available() > 0) return welcome.read()
                        entered.countDown()
                        assertTrue(proceed.await(5, TimeUnit.SECONDS))
                        throw CancellationException("Reader cancelled")
                    }
                }
            }
        }.also { sockets.add(it) }
        val device = BluetoothDevice("cancelled-reader", cancelled)
        try {
            SppController.connect(device)
            awaitConnected()
            await(entered)
            val reader = job("readerJob")
            proceed.countDown()
            withTimeout(5_000) { reader.join() }
            assertTrue(reader.isCancelled)
            assertEquals(listOf(SppStatusReason.CONNECTED), events.map { it.reason })
            assertEquals(1, device.connectionAttempts.get())

            SppController.connect(BluetoothDevice("fresh-reader", socket()))
            awaitConnected()
            assertTrue(SppController.sendControl("test", "fresh"))
        } finally { proceed.countDown() }
    }

    @Test fun cancelledWriterFailsPendingReceiptsWithoutPublishingWriteFailureOrRetrying() = runBlocking {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val cancelled = object : BluetoothSocket() {
            override fun getOutputStream(): OutputStream {
                val output = super.getOutputStream()
                return object : OutputStream() {
                    override fun write(value: Int) = output.write(value)
                    override fun write(bytes: ByteArray) {
                        if (bytes[1] == SppFrameType.CONTROL) {
                            entered.countDown()
                            assertTrue(proceed.await(5, TimeUnit.SECONDS))
                            throw CancellationException("Writer cancelled")
                        }
                        output.write(bytes)
                    }
                }
            }
        }.also { sockets.add(it) }
        val device = BluetoothDevice("cancelled-writer", cancelled)
        try {
            SppController.connect(device)
            awaitConnected()
            val writer = job("writerJob")
            assertTrue(SppController.sendControl("test", "cancel"))
            await(entered)
            val outbox = checkNotNull(SppController.captureTextRequest("pending")).sessionOutbox
            val pending = outbox.sendStaged(1, StagedText.frames(1, listOf(byteArrayOf(1))))
            proceed.countDown()
            withTimeout(5_000) { writer.join() }
            assertTrue(writer.isCancelled)
            assertFalse(withTimeout(1_000) { pending.await() })
            assertEquals(listOf(SppStatusReason.CONNECTED), events.map { it.reason })
            assertEquals(1, device.connectionAttempts.get())

            SppController.connect(BluetoothDevice("fresh-writer", socket()))
            awaitConnected()
            assertTrue(SppController.sendControl("test", "fresh"))
        } finally { proceed.countDown() }
    }

    @Test fun socketConnectionAloneDoesNotPublishReadyOrAcceptInput() = runBlocking {
        val pending = socket().apply { autoWelcome = false }
        SppController.connect(BluetoothDevice("pending", pending))
        await(pending.helloWritten)

        // Writer can flush HELLO before the connection coroutine runs drainNotifications() after releasing connectLock.
        withTimeout(5_000) { SppController.connectionState.first { it.phase == SppPhase.HANDSHAKING } }
        assertEquals(SppPhase.HANDSHAKING, SppController.connectionState.value.phase)
        assertFalse(SppController.isConnected())
        assertEquals(0, statuses.count { it })
        assertNull(SppController.captureTextRequest("too early"))
        assertFalse(SppController.sendControl("test", "too early"))
        assertNull(SppController.captureTouchDestination("pending"))
        assertFalse(SppController.sendTouch(touchPayload(1), SppSessionId("pending", 0)))

        pending.receiveWelcome()
        awaitConnected()
        assertEquals(SppPhase.READY, SppController.connectionState.value.phase)
        assertTrue(SppController.isConnected())
        assertNotNull(SppController.captureTextRequest("ready"))
    }

    @Test fun touchOwnerRejectsWrongHostHandshakeAndReplacementIncludingSameAddress() {
        for (replacementAddress in listOf("B", "A")) {
            SppController.disconnect()
            SppController.connect(BluetoothDevice("A", socket()))
            awaitConnected()
            val old = checkNotNull(SppController.captureTouchDestination("A"))
            assertNull(SppController.captureTouchDestination("B"))
            val fresh = RecordingSocket().also { sockets.add(it); it.autoWelcome = false }
            SppController.disconnect()
            SppController.connect(BluetoothDevice(replacementAddress, fresh))
            await(fresh.helloWritten)
            assertNull(SppController.captureTouchDestination(replacementAddress))
            assertFalse(SppController.sendTouch(touchPayload(1), old))
            fresh.receiveWelcome()
            awaitConnected()
            val current = checkNotNull(SppController.captureTouchDestination(replacementAddress))
            assertTrue(current.generation > old.generation)
            val payload = TouchPacket().apply { contacts.add(TouchPacket.Contact(0, 4, 30, 0, 0)) }.toByteArray()
            assertFalse(SppController.sendTouch(payload, old))
            assertTrue(SppController.sendTouch(payload, current))
            assertTrue(SppController.sendControl("barrier", "touch"))
            assertArrayEquals(payload, fresh.touchesBeforeBarrier().single().payload)
        }
    }

    @Test fun delayedMouseBatchCannotReachReplacementControllersOutbox() = runBlocking {
        for (replacementAddress in listOf("B", "A")) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                var host = "A"
                SppController.disconnect()
                SppController.connect(BluetoothDevice(host, socket()))
                awaitConnected()
                val mouse = SppMouseSink(scope, { SppController.captureTouchDestination(host) }) { owner, bytes ->
                    SppController.sendTouch(bytes, owner)
                }
                mouse.update(10, 0, false, false, 0)
                mouse.update(20, 0, false, false, 0)
                SppController.disconnect()
                host = replacementAddress
                val fresh = RecordingSocket().also { sockets.add(it) }
                SppController.connect(BluetoothDevice(host, fresh))
                awaitConnected()
                withTimeout(2_000) { scope.coroutineContext[Job]!!.children.toList().joinAll() }
                mouse.update(30, 0, false, false, 0)
                withTimeout(2_000) { scope.coroutineContext[Job]!!.children.toList().joinAll() }
                assertTrue(SppController.sendControl("barrier", "touch"))
                val expected = TouchPacket().apply { contacts.add(TouchPacket.Contact(0, 4, 30, 0, 0)) }.toByteArray()
                // Ignore the timestamp, compare the complete contact count/state/deltas.
                assertArrayEquals(expected.copyOfRange(4, expected.size),
                    fresh.touchesBeforeBarrier().single().payload.let { it.copyOfRange(4, it.size) })
            } finally { scope.cancel() }
        }
    }

    @Test fun sharedWelcomesNegotiateReadinessCapabilitiesAndPayloadLimits() {
        for ((name, bitmap, maxPayload) in listOf(
            Triple("welcome_windows", 0x19ef, SppFrame.MAX_PAYLOAD_SIZE),
            Triple("welcome_linux", 0x21, SppFrame.MAX_PAYLOAD_SIZE),
            Triple("welcome_small", 0x21, 32),
        )) {
            val pending = socket().apply { autoWelcome = false }
            SppController.connect(BluetoothDevice(name, pending))
            await(pending.helloWritten)
            assertFalse(name, SppController.isConnected())
            val welcome = ProtocolFixtures.frame(name)
            pending.receiveFrame(welcome.type.toInt(), welcome.payload)
            awaitConnected()
            assertTrue(name, SppController.isConnected())
            assertEquals(name, bitmap, SppController.capabilities!!.bitmap.toInt())
            val request = SppController.captureTextRequest("x".repeat(40), name)!!
            assertTrue(name, request.chunks.all { it.size <= maxPayload - 8 })
            val closed = CountDownLatch(1)
            SppController.disconnect { closed.countDown() }
            await(closed)
        }
    }

    @Test fun sharedShortAndBelowBaselineWelcomesAreRejectedBeforeReadiness() {
        for (name in listOf("welcome_short", "welcome_legacy")) {
            val pending = socket().apply { autoWelcome = false }
            SppController.connect(BluetoothDevice(name, pending))
            await(pending.helloWritten)
            val welcome = ProtocolFixtures.frame(name)
            pending.receiveFrame(welcome.type.toInt(), welcome.payload)
            assertTrue(name, disconnectedEvents.tryAcquire(5, TimeUnit.SECONDS))
            assertFalse(name, SppController.isConnected())
            assertEquals(name, 0, statuses.count { it })
        }
    }

    @Test fun manualOffBeforeWelcomeRejectsLateSuccessAndSurvivesAutomaticReattachment() {
        val pending = socket().apply { autoWelcome = false }
        val recovered = socket()
        val device = BluetoothDevice("same-host", pending, recovered)
        SppController.connect(device)
        await(pending.helloWritten)
        val reader = job("readerJob")

        SppController.disconnectByUser(device.address)
        pending.receiveWelcome()
        runBlocking { withTimeout(5000) { reader.join() } }
        SppController.connectAutomatically(device)

        assertEquals(1, device.connectionAttempts.get())
        assertFalse(SppController.isConnected())
        assertEquals(SppPhase.IDLE, SppController.connectionState.value.phase)
        assertEquals(0, statuses.count { it })

        SppController.connect(device)
        awaitConnected()
        assertEquals(2, device.connectionAttempts.get())
        assertTrue(SppController.isConnected())
    }

    @Test fun invalidWelcomeCannotAnnounceReadiness() {
        val pending = socket().apply { autoWelcome = false }
        SppController.connect(BluetoothDevice("invalid-welcome", pending))
        await(pending.helloWritten)
        pending.receiveFrame(0x08, byteArrayOf())

        assertTrue(disconnectedEvents.tryAcquire(5, TimeUnit.SECONDS))
        assertEquals(SppPhase.INCOMPATIBLE, SppController.connectionState.value.phase)
        assertFalse(SppController.isConnected())
        assertEquals(0, statuses.count { it })
        assertEquals("invalid-welcome", events.single().session.address)
        assertEquals(SppStatusReason.INCOMPATIBLE_PEER, events.single().reason)
    }

    @Test fun incompatibleWelcomeStopsRetryUntilManualReconnect() {
        for ((name, payload) in listOf(
            "major-2" to byteArrayOf(2, 0, 0, 0x21, 0x40, 0),
            "too-short" to byteArrayOf(1, 0, 0),
            "below-baseline" to byteArrayOf(1, 0, 0, 0x01, 0x40, 0),
        )) {
            events.clear()
            disconnectedEvents.drainPermits()
            val incompatible = socket().apply { autoWelcome = false }
            val upgraded = socket()
            val device = BluetoothDevice(name, incompatible, upgraded)
            SppController.connect(device)
            await(incompatible.helloWritten)
            incompatible.receiveFrame(SppFrameType.WELCOME.toInt(), payload)

            assertTrue(name, disconnectedEvents.tryAcquire(5, TimeUnit.SECONDS))
            assertEquals(name, SppStatusReason.INCOMPATIBLE_PEER, events.single().reason)
            assertEquals(name, SppPhase.INCOMPATIBLE, SppController.connectionState.value.phase)
            assertEquals(name, name, SppController.connectionState.value.address)
            assertFalse(name, SppController.isConnected())
            assertEquals(name, 1, device.connectionAttempts.get())

            // After the peer is updated, an explicit user connect clears INCOMPATIBLE.
            SppController.connect(device)
            awaitConnected()
            assertEquals(name, 2, device.connectionAttempts.get())
            assertEquals(name, SppPhase.READY, SppController.connectionState.value.phase)
            val closed = CountDownLatch(1)
            SppController.disconnect { closed.countDown() }
            await(closed)
        }
    }

    @Test fun missingWelcomeTimesOutWithoutDowngradingToFalseSuccess() {
        val pending = socket().apply { autoWelcome = false }
        SppController.connect(BluetoothDevice("silent-peer", pending))
        await(pending.helloWritten)

        assertTrue(disconnectedEvents.tryAcquire(7, TimeUnit.SECONDS))
        await(pending.closeStarted)
        assertEquals(SppPhase.FAILED, SppController.connectionState.value.phase)
        assertFalse(SppController.isConnected())
        assertEquals(0, statuses.count { it })
        assertEquals("silent-peer", events.single().session.address)
        assertEquals(SppStatusReason.HANDSHAKE_TIMEOUT, events.single().reason)
    }

    @Test fun duplicateConnectDoesNotReplaceAnInFlightAttempt() {
        val pending = socket().apply { blockInput = true }
        val device = BluetoothDevice("same-host", pending, socket())
        SppController.connect(device)
        await(pending.inputRequested)
        SppController.connect(device)

        assertEquals(1, device.connectionAttempts.get())
        assertEquals(SppPhase.CONNECTING, SppController.connectionState.value.phase)
        pending.allowInput.countDown()
        awaitConnected()
    }

    @Test fun obsoleteConnectionCannotPublishAfterStreamsBecomeAvailable() {
        val old = socket().apply { blockInput = true }
        SppController.connect(BluetoothDevice("old", old))
        await(old.inputRequested)
        val oldJob = connectionJob()
        val current = socket()
        SppController.connect(BluetoothDevice("current", current))
        await(current.helloWritten)
        awaitConnected()
        old.allowInput.countDown()
        runBlocking { withTimeout(5000) { oldJob.join() } }

        assertEquals("Only the current connection may announce success", 1, statuses.count { it })
        assertTrue(SppController.isConnected())
        assertTrue(SppController.sendControl("test", "current"))
    }

    @Test fun slowOldSocketCloseCannotCancelNewConnectionOrReportItDisconnected() {
        val old = socket().apply { blockClose = true }
        SppController.connect(BluetoothDevice("old", old))
        await(old.helloWritten)
        awaitConnected()
        val disconnect = thread(name = "test-disconnect") { SppController.disconnect() }
        try {
            await(old.closeStarted)
            val current = socket()
            SppController.connect(BluetoothDevice("current", current))
            await(current.helloWritten)
            awaitConnected()
            old.allowClose.countDown()
            disconnect.join(5000)

            assertFalse("Manual disconnect must return", disconnect.isAlive)
            assertTrue(SppController.isConnected())
            assertTrue("Old cleanup must leave the current outbox open", SppController.sendControl("test", "current"))
            assertEquals("Old cleanup must not emit a late disconnected status", true, statuses.last())
        } finally {
            old.allowClose.countDown()
            disconnect.join(5000)
        }
    }

    @Test fun manualDisconnectReturnsBeforeSlowSocketCloseAndSignalsCompletion() {
        val connected = socket().apply { blockClose = true }
        SppController.connect(BluetoothDevice("slow-close", connected))
        await(connected.helloWritten)
        awaitConnected()
        val closed = CountDownLatch(1)

        SppController.disconnect { closed.countDown() }

        await(connected.closeStarted)
        assertEquals("Completion must wait for socket.close", 1L, closed.count)
        connected.allowClose.countDown()
        await(closed)
    }

    @Test fun hostSwitchNoticeBelongsToDepartingSessionInsteadOfNewTarget() {
        SppController.connect(BluetoothDevice("old-host", socket()))
        awaitConnected()
        val old = SppSessionId("old-host", SppController.captureTextRequest("owner")!!.generation)

        SppController.connect(BluetoothDevice("new-host", socket()))
        awaitConnected()
        val current = SppSessionId("new-host", SppController.captureTextRequest("owner")!!.generation)

        assertTrue(current.generation > old.generation)
        assertEquals(listOf(
            SppStatusEvent(old, SppStatusReason.CONNECTED),
            SppStatusEvent(old, SppStatusReason.HOST_SWITCH),
            SppStatusEvent(current, SppStatusReason.CONNECTED),
        ), events.toList())
    }

    @Test fun disconnectNoticeRetainsTheOwnerClearedByDetachAndIsNotRepeated() {
        val device = BluetoothDevice("manual-off", socket())
        SppController.connect(device)
        awaitConnected()
        val owner = SppSessionId(device.address, SppController.captureTextRequest("owner")!!.generation)

        SppController.disconnectByUser(device.address)
        SppController.disconnect()

        assertEquals(listOf(
            SppStatusEvent(owner, SppStatusReason.CONNECTED),
            SppStatusEvent(owner, SppStatusReason.DISCONNECT_REQUESTED),
        ), events.toList())
    }

    @Test fun repeatedDisconnectWaitsForAlreadyClosingSocket() {
        val connected = socket().apply { blockClose = true }
        SppController.connect(BluetoothDevice("shared-close", connected))
        await(connected.helloWritten)
        awaitConnected()
        val firstClosed = CountDownLatch(1)
        val secondClosed = CountDownLatch(1)

        SppController.disconnect { firstClosed.countDown() }
        await(connected.closeStarted)
        SppController.disconnect { secondClosed.countDown() }

        assertEquals(1L, firstClosed.count)
        assertEquals("A repeated disconnect must join the active close", 1L, secondClosed.count)
        connected.allowClose.countDown()
        await(firstClosed)
        await(secondClosed)
    }

    @Test fun socketCloseFailureIsReportedToShutdownCaller() {
        val connected = socket().apply { failClose = true }
        SppController.connect(BluetoothDevice("failed-close", connected))
        await(connected.helloWritten)
        awaitConnected()
        val completed = CountDownLatch(1)
        var succeeded: Boolean? = null

        SppController.disconnectWithResult {
            succeeded = it
            completed.countDown()
        }

        await(completed)
        assertEquals(false, succeeded)
    }

    @Test fun disconnectWaitsForTimeoutTriggeredCloseAndReportsItsFailure() = runBlocking {
        val enteredConnect = CountDownLatch(1)
        val timeoutCloseStarted = CountDownLatch(1)
        val allowTimeoutClose = CountDownLatch(1)
        val timeoutCloseFinished = CountDownLatch(1)
        val firstClose = java.util.concurrent.atomic.AtomicBoolean(true)
        val socket = object : BluetoothSocket() {
            override fun connect() {
                enteredConnect.countDown()
                assertTrue(timeoutCloseStarted.await(12, TimeUnit.SECONDS))
                throw java.io.IOException("Connect interrupted by timeout close")
            }

            override fun close() {
                // A repeated close may return while the first platform close is still blocked.
                if (!firstClose.compareAndSet(true, false)) return
                timeoutCloseStarted.countDown()
                try {
                    assertTrue(allowTimeoutClose.await(10, TimeUnit.SECONDS))
                    throw java.io.IOException("Timeout close failed")
                } finally { timeoutCloseFinished.countDown() }
            }
        }.also { sockets.add(it) }
        val completed = CountDownLatch(1)
        var clean: Boolean? = null
        try {
            SppController.connect(BluetoothDevice("timeout-close", socket))
            await(enteredConnect)
            val connecting = connectionJob()
            assertTrue("The real connect deadline must trigger close", timeoutCloseStarted.await(12, TimeUnit.SECONDS))
            withTimeout(3_000) { connecting.join() }
            SppController.disconnectWithResult {
                clean = it
                completed.countDown()
            }
            assertFalse("Cleanup must include the timeout's still-running close", completed.await(200, TimeUnit.MILLISECONDS))
            allowTimeoutClose.countDown()
            await(completed)
            assertEquals("The timeout close failure must reach the cleanup caller", false, clean)
        } finally {
            allowTimeoutClose.countDown()
            assertTrue(timeoutCloseFinished.await(5, TimeUnit.SECONDS))
        }
    }

    @Test fun manualDisconnectRejectsLateConnectionSuccess() {
        val pending = socket().apply { blockInput = true }
        SppController.connect(BluetoothDevice("pending", pending))
        await(pending.inputRequested)
        val job = connectionJob()
        SppController.disconnect()
        pending.allowInput.countDown()
        runBlocking { withTimeout(5000) { job.join() } }

        assertFalse(SppController.isConnected())
        assertFalse(SppController.sendControl("test", "disconnected"))
        assertEquals(0, statuses.count { it })
    }

    @Test fun acceptedTextCannotMoveToANewerSession() = runBlocking {
        val old = socket()
        SppController.connect(BluetoothDevice("old-text-host", old))
        await(old.helloWritten)
        awaitConnected()
        val accepted = SppController.captureTextRequest("belongs-to-old")!!

        val current = socket()
        SppController.connect(BluetoothDevice("new-text-host", current))
        await(current.helloWritten)
        awaitConnected()

        assertEquals(SppDeliveryResult.FAILED, SppController.sendText(accepted, 1_000))
    }

    @Test fun textAcceptanceRejectsAnSppEndpointDifferentFromTheCapturedHidHost() {
        val current = socket()
        SppController.connect(BluetoothDevice("current-host", current))
        await(current.helloWritten)
        awaitConnected()

        assertNull(SppController.captureTextRequest("stale command", "old-host"))
        assertNotNull(SppController.captureTextRequest("current command", "current-host"))
    }

    @Test fun sameAddressReconnectDropsPriorNegotiationEvenWhileOldSocketIsClosing() = runBlocking {
        val old = socket().apply { autoWelcome = false; blockClose = true }
        val fresh = socket().apply { autoWelcome = false }
        val device = BluetoothDevice("same-host", old, fresh)
        SppController.connect(device)
        await(old.helloWritten)
        val small = ProtocolFixtures.frame("welcome_small")
        old.receiveFrame(small.type.toInt(), small.payload)
        awaitConnected()
        val accepted = SppController.captureTextRequest("x".repeat(40))!!

        SppController.disconnect()
        await(old.closeStarted)
        SppController.connect(device)
        await(fresh.helloWritten)
        assertNull("Previous capabilities must not make a new session ready", SppController.capabilities)
        assertFalse(SppController.isConnected())
        assertNull(SppController.captureTextRequest("too early"))
        old.allowClose.countDown()
        fresh.receiveWelcome() // This peer advertises no explicit payload limit.
        awaitConnected()

        val current = SppController.captureTextRequest("x".repeat(40))!!
        assertTrue(current.generation > accepted.generation)
        assertEquals("Prior 32-byte limit must not survive", 1, current.chunks.size)
        assertEquals(40, current.chunks.single().size)
        assertEquals(SppDeliveryResult.FAILED, SppController.sendText(accepted, 1_000))
        assertTrue(SppController.sendControl("test", "fresh"))
    }

    @Test fun replacingSessionFailsItsPendingTextWithoutClosingTheNewOutbox() = runBlocking {
        val old = socket()
        val fresh = socket()
        val device = BluetoothDevice("same-host", old, fresh)
        SppController.connect(device)
        awaitConnected()
        val accepted = SppController.captureTextRequest("pending text")!!
        val pending = async(start = CoroutineStart.UNDISPATCHED) { SppController.sendText(accepted, 5_000) }
        assertFalse("Fake peer never confirms the pending TEXT", pending.isCompleted)

        SppController.disconnect()
        SppController.connect(device)
        awaitConnected()
        assertEquals(SppDeliveryResult.FAILED, withTimeout(1_000) { pending.await() })
        assertFalse(accepted.sessionOutbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf(1))))
        val current = SppController.captureTextRequest("current text")!!
        assertNotSame(accepted.sessionOutbox, current.sessionOutbox)
        assertTrue(SppController.sendControl("test", "fresh"))
    }

    @Test fun failedConnectionStopsWithoutBackgroundRetryUntilNextBluetoothConnection() {
        val failed = socket().apply { failInput = true }
        val recovered = socket()
        val device = BluetoothDevice("same-host", failed, recovered)
        SppController.connectAutomatically(device)

        assertTrue(disconnectedEvents.tryAcquire(5, TimeUnit.SECONDS))
        assertEquals(SppStatusReason.CONNECT_FAILED, events.single().reason)
        assertEquals(SppPhase.FAILED, SppController.connectionState.value.phase)
        assertEquals("Closed Helper must not trigger background polling retries", 1, device.connectionAttempts.get())
        assertFalse(connectedEvents.tryAcquire(250, TimeUnit.MILLISECONDS))
        assertEquals(1, device.connectionAttempts.get())

        // A new Bluetooth connection triggers automatic SPP reconnect.
        SppController.connectAutomatically(device)
        awaitConnected()
        await(recovered.helloWritten)
        assertEquals(2, device.connectionAttempts.get())
        assertEquals(listOf(false, true), statuses.toList())
        assertTrue(SppController.sendControl("test", "recovered"))
    }

    @Test fun remoteHelperCloseStopsWithoutBackgroundRetryUntilNextBluetoothConnection() {
        val connected = socket()
        val recovered = socket()
        val device = BluetoothDevice("same-host", connected, recovered)
        SppController.connectAutomatically(device)
        await(connected.helloWritten)
        awaitConnected()

        // Simulate the Helper process closing while Bluetooth stays connected.
        connected.close()

        assertTrue(disconnectedEvents.tryAcquire(5, TimeUnit.SECONDS))
        assertEquals(SppPhase.FAILED, SppController.connectionState.value.phase)
        assertEquals(1, device.connectionAttempts.get())
        assertFalse(connectedEvents.tryAcquire(250, TimeUnit.MILLISECONDS))
        assertEquals(1, device.connectionAttempts.get())

        // Reconnects when a new Bluetooth connection occurs.
        SppController.connectAutomatically(device)
        awaitConnected()
        await(recovered.helloWritten)
        assertEquals(2, device.connectionAttempts.get())
        assertEquals(listOf(true, false, true), statuses.toList())
        assertTrue(SppController.sendControl("test", "recovered"))
    }

    @Test fun helper107WithoutFineScrollBitRejectsState7WhileKeepingLegacyScroll() {
        val legacySocket = socket().apply { autoWelcome = false }
        SppController.connect(BluetoothDevice("helper-1.0.7", legacySocket))
        await(legacySocket.helloWritten)
        legacySocket.receiveFrame(SppFrameType.WELCOME.toInt(), byteArrayOf(1, 0, 0x09, 0xEF.toByte(), 0x40, 0))
        awaitConnected()

        val session = checkNotNull(SppController.captureTouchDestination("helper-1.0.7"))
        assertFalse(SppController.supportsFineScroll(session))

        val fineWheel = TouchPacket().apply { contacts.add(TouchPacket.Contact(0, 7, 0, 30, 0)) }.toByteArray()
        val legacyVWheel = TouchPacket().apply { contacts.add(TouchPacket.Contact(0, 4, 0, 0, 1)) }.toByteArray()
        val legacyHWheel = TouchPacket().apply { contacts.add(TouchPacket.Contact(0, 6, 1, 0, 0)) }.toByteArray()
        assertFalse(SppController.sendTouch(fineWheel, session))
        assertTrue(SppController.sendTouch(legacyVWheel, session))
        assertTrue(SppController.sendTouch(legacyHWheel, session))
    }

    @Test fun captureTextRequestRejectsReplacedSameAddressSession() {
        val first = socket()
        val second = socket()
        val device = BluetoothDevice("same-host", first, second)
        SppController.connect(device)
        awaitConnected()
        val oldSession = checkNotNull(SppController.captureTextDestination(device.address))

        SppController.disconnect()
        SppController.connect(device)
        awaitConnected()
        val newSession = checkNotNull(SppController.captureTextDestination(device.address))
        assertNotEquals(oldSession, newSession)

        assertNull(SppController.captureTextRequest("line1\nline2", device.address, oldSession))
        assertNotNull(SppController.captureTextRequest("line1\nline2", device.address, newSession))
    }

    @Test fun stateCollectorAndStatusListenerRunOutsideConnectLock() = runBlocking {
        val lockFreeChecks = CopyOnWriteArrayList<String>()
        val collectJob = async(start = CoroutineStart.UNDISPATCHED, context = kotlinx.coroutines.Dispatchers.Unconfined) {
            SppController.connectionState.collect { status ->
                var acquired = false
                val probe = thread(name = "spp-lock-probe") {
                    SppController.isConnected()
                    acquired = true
                }
                probe.join(2_000)
                assertTrue("connectLock held during connectionState emission (${status.phase})", acquired)
                lockFreeChecks.add("state:${status.phase}")
            }
        }
        val previousListener = SppController::class.java.getDeclaredField("statusListener").run {
            isAccessible = true
            @Suppress("UNCHECKED_CAST")
            get(SppController) as? ((SppStatusEvent) -> Unit)
        }
        SppController.setStatusListener { event ->
            var acquired = false
            val probe = thread(name = "spp-listener-lock-probe") {
                SppController.isConnected()
                acquired = true
            }
            probe.join(2_000)
            assertTrue("connectLock held during statusListener (${event.reason})", acquired)
            lockFreeChecks.add("event:${event.reason}")
            previousListener?.invoke(event)
        }
        try {
            val s = socket()
            val device = BluetoothDevice("lock-free", s)
            SppController.connect(device)
            awaitConnected()
            SppController.disconnectByUser(device.address)
            assertEquals(SppPhase.IDLE, SppController.connectionState.value.phase)
            assertTrue(lockFreeChecks.contains("state:${SppPhase.CONNECTING}"))
            assertTrue(lockFreeChecks.contains("state:${SppPhase.READY}"))
            assertTrue(lockFreeChecks.contains("state:${SppPhase.IDLE}"))
            assertTrue(lockFreeChecks.contains("event:${SppStatusReason.CONNECTED}"))
            assertTrue(lockFreeChecks.contains("event:${SppStatusReason.DISCONNECT_REQUESTED}"))
        } finally {
            collectJob.cancel()
        }
    }

    private fun socket() = BluetoothSocket().also { sockets.add(it) }
    private fun awaitConnected() = assertTrue(connectedEvents.tryAcquire(5, TimeUnit.SECONDS))
    private fun await(latch: CountDownLatch) = assertTrue("Timed out waiting for I/O boundary", latch.await(5, TimeUnit.SECONDS))

    private fun awaitNotificationsQuiescent() {
        val queue = SppController::class.java.getDeclaredField("pendingNotifications").run {
            isAccessible = true
            get(SppController) as java.util.ArrayDeque<*>
        }
        val draining = SppController::class.java.getDeclaredField("notificationDraining").run {
            isAccessible = true
            get(SppController) as java.util.concurrent.atomic.AtomicBoolean
        }
        val lock = SppController::class.java.getDeclaredField("connectLock").run {
            isAccessible = true
            checkNotNull(get(SppController))
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val idle = !draining.get() && synchronized(lock) { queue.isEmpty() } && !draining.get()
            if (idle) return
            if (System.nanoTime() >= deadline) fail("Timed out waiting for SPP notifications to drain")
            Thread.sleep(1)
        }
    }

    private fun connectionJob(): Job = job("connectionJob")
    private fun job(name: String): Job {
        val owner = SppController::class.java.getDeclaredField("session").run {
            isAccessible = true
            checkNotNull(get(SppController))
        }
        return owner.javaClass.getDeclaredField(name).run {
            isAccessible = true
            get(owner) as Job
        }
    }
}
