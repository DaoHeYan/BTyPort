package io.github.daoheyan.btyport.spp

import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.StagedText
import io.github.daoheyan.btyport.state.SppStatusReason
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SppTextSenderTest {
    @Test fun negotiatedRejectionLeavesTransportUsableForAFreshInputContext() = runBlocking {
        val owner = Owner()
        val request = owner.request().copy(definiteRejection = true).also { owner.current = it }
        val commits = kotlinx.coroutines.channels.Channel<Int>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val writer = launch {
            request.sessionOutbox.writeTo(object : java.io.OutputStream() {
                override fun write(value: Int) = Unit
                override fun write(bytes: ByteArray) {
                    if (bytes[1] == SppFrameType.TEXT_COMMIT)
                        check(commits.trySend(java.nio.ByteBuffer.wrap(bytes, 4, 4).int).isSuccess)
                }
            })
        }
        fun result(id: Int, status: Byte) = java.nio.ByteBuffer.allocate(5).putInt(id).put(status).array()
        val sender = SppTextSender(owner)
        try {
            val first = async { sender.send(request, 2000) }
            val id = withTimeout(2000) { commits.receive() }
            request.sessionOutbox.onTextResult(result(id + 1, 1))
            assertFalse(first.isCompleted)
            request.sessionOutbox.onTextResult(result(id, 1))
            assertEquals(SppDeliveryResult.REJECTED_BEFORE_INJECTION, withTimeout(2000) { first.await() })
            assertTrue(owner.failures.isEmpty())
            assertFalse(owner.textInFlight)
            val fresh = request.copy(chunks = listOf("fresh中🙂".toByteArray())).also { owner.current = it }
            val next = async { sender.send(fresh, 2000) }
            val nextId = withTimeout(2000) { commits.receive() }
            request.sessionOutbox.onTextResult(result(id, 1)) // Late duplicate cannot reject fresh input.
            assertFalse(next.isCompleted)
            request.sessionOutbox.onTextResult(result(nextId, 0))
            assertEquals(SppDeliveryResult.DELIVERED, withTimeout(2000) { next.await() })
            assertTrue(owner.failures.isEmpty())
        } finally { request.sessionOutbox.close(); writer.cancelAndJoin(); commits.close() }
    }

    @Test fun unknownFailureStatusStillRetiresAnOptedInSession() = verifyFailureStatus(2, true)
    @Test fun statusOneWithoutNegotiationStillRetiresSession() = verifyFailureStatus(1, false)

    private fun verifyFailureStatus(status: Byte, negotiated: Boolean) = runBlocking {
        val owner = Owner()
        val request = owner.request().copy(definiteRejection = negotiated).also { owner.current = it }
        val writer = launch {
            request.sessionOutbox.writeTo(object : java.io.OutputStream() {
                override fun write(value: Int) = Unit
                override fun write(bytes: ByteArray) {
                    if (bytes[1] == SppFrameType.TEXT_COMMIT) {
                        val id = java.nio.ByteBuffer.wrap(bytes, 4, 4).int
                        request.sessionOutbox.onTextResult(java.nio.ByteBuffer.allocate(5).putInt(id).put(status).array())
                    }
                }
            })
        }
        try {
            // The test must fail before the sender's deadline if a matching status is ignored.
            assertEquals(SppDeliveryResult.FAILED, withTimeout(2000) { SppTextSender(owner).send(request, 10_000) })
            assertEquals(listOf(request.generation to SppStatusReason.STAGED_UNCONFIRMED), owner.failures)
        } finally { request.sessionOutbox.close(); writer.cancelAndJoin() }
    }
    @Test fun shortStagedTextUsesTheShortDeadlineAndRetiresAnUnknownResult() = runBlocking {
        val owner = Owner()
        val request = owner.request()
        assertEquals(SppDeliveryResult.FAILED, withTimeout(2000) { SppTextSender(owner).send(request, 50) })
        assertFalse(owner.textInFlight)
        assertEquals(listOf(request.generation to SppStatusReason.STAGED_UNCONFIRMED), owner.failures)
        assertFalse(request.sessionOutbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf(1))))
    }
    @Test fun callerTimeoutPropagatesAndFailsOnlyItsStagedSessionAsCancelled() = runBlocking {
        val owner = Owner()
        val sender = SppTextSender(owner)
        val request = owner.request()
        try {
            withTimeout(100) { sender.send(request, 5_000) }
            fail("Caller timeout must propagate")
        } catch (_: TimeoutCancellationException) {
            assertFalse(owner.textInFlight)
            assertEquals(listOf(request.generation to SppStatusReason.STAGED_CANCELLED), owner.failures)
            assertFalse(request.sessionOutbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf(1))))
        }
    }

    @Test fun failedStagedCommandInvalidatesSessionBeforeQueuedTextCanEnter() =
        verifyInvalidationBeforeUnlock(cancel = false)

    @Test fun cancelledStagedCommandInvalidatesSessionBeforeQueuedTextCanEnter() =
        verifyInvalidationBeforeUnlock(cancel = true)

    private fun verifyInvalidationBeforeUnlock(cancel: Boolean) = runBlocking {
        // Resume mutex waiters immediately to expose the unlock-before-failure window.
        val inlineDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) = block.run()
        }
        val outbox = SppOutbox()
        var failed = false
        var failureReason: SppStatusReason? = null
        var checkedBeforeFailure = false
        val owner = object : SppTextSender.SessionAccess {
            override fun beginText(request: SppTextRequest): Boolean {
                checkedBeforeFailure = !failed
                return !failed
            }
            override fun finishText(request: SppTextRequest) = Unit
            override fun fail(request: SppTextRequest, reason: SppStatusReason) {
                failed = true
                failureReason = reason
                outbox.close()
            }
        }
        val sender = SppTextSender(owner)
        val writer = launch(inlineDispatcher) { outbox.writeTo(java.io.ByteArrayOutputStream()) }
        val staged = SppTextRequest(1, outbox, listOf("text".toByteArray()))
        val first = async(inlineDispatcher) { sender.send(staged, 5_000) }
        val next = async(inlineDispatcher) { sender.send(staged.copy(chunks = listOf("next".toByteArray())), 5_000) }
        assertFalse(first.isCompleted)
        assertFalse(next.isCompleted)
        if (cancel) {
            first.cancelAndJoin()
            assertTrue(first.isCancelled)
        } else {
            outbox.close()
            assertEquals(SppDeliveryResult.FAILED, first.await())
        }
        assertEquals(SppDeliveryResult.FAILED, next.await())
        assertTrue(failed)
        val expected = if (cancel) SppStatusReason.STAGED_CANCELLED else SppStatusReason.STAGED_UNCONFIRMED
        assertEquals(expected, failureReason)
        assertFalse("Queued text must not enter the failed session before invalidation", checkedBeforeFailure)
        writer.cancelAndJoin()
    }

    @Test fun activeStagedCancellationFailsOnlyTheAcceptedGenerationAndPropagates() = runBlocking {
        val owner = Owner()
        val sender = SppTextSender(owner)
        val request = owner.request()
        val job = async(start = CoroutineStart.UNDISPATCHED) { sender.send(request, 5_000) }
        assertTrue(owner.textInFlight)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertFalse(owner.textInFlight)
        assertEquals(listOf(request.generation to SppStatusReason.STAGED_CANCELLED), owner.failures)
        assertFalse(request.sessionOutbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf(1))))
    }

    @Test fun aFailedStagedReceiptStopsTheCommandWithoutRetryingAnotherSession() = runBlocking {
        val owner = Owner()
        val sender = SppTextSender(owner)
        val request = owner.request()
        val job = async(start = CoroutineStart.UNDISPATCHED) { sender.send(request, 5_000) }
        request.sessionOutbox.close()
        assertEquals(SppDeliveryResult.FAILED, job.await())
        assertFalse(owner.textInFlight)
        assertEquals(listOf(request.generation to SppStatusReason.STAGED_UNCONFIRMED), owner.failures)
    }

    @Test fun aReplacementSessionWaitsForTheSharedMutexAndCanCancelBeforeBeginningStaged() = runBlocking {
        val owner = Owner()
        val sender = SppTextSender(owner)
        val old = owner.request()
        val oldJob = async(start = CoroutineStart.UNDISPATCHED) { sender.send(old, 5_000) }
        val replacement = owner.request()
        val replacementJob = async(start = CoroutineStart.UNDISPATCHED) { sender.send(replacement, 5_000) }
        assertFalse(replacementJob.isCompleted)
        assertTrue("The old command still owns the text deadline", owner.textInFlight)
        replacementJob.cancelAndJoin()
        assertTrue(owner.failures.isEmpty())
        assertTrue(replacement.sessionOutbox.send(SppFrame(SppFrameType.CONTROL, byteArrayOf(1))))
        oldJob.cancelAndJoin()
        old.sessionOutbox.close()
        replacement.sessionOutbox.close()
    }

    private class Owner : SppTextSender.SessionAccess {
        var current: SppTextRequest? = null
        var textInFlight = false
        private var generation = 0L
        val failures = mutableListOf<Pair<Long, SppStatusReason>>()
        fun request(): SppTextRequest =
            SppTextRequest(++generation, SppOutbox(), listOf("text".toByteArray()))
                .also { current = it }
        private fun isCurrent(request: SppTextRequest): Boolean = current === request
        override fun beginText(request: SppTextRequest): Boolean {
            if (!isCurrent(request)) return false
            textInFlight = true
            return true
        }
        override fun finishText(request: SppTextRequest) {
            if (isCurrent(request)) textInFlight = false
        }
        override fun fail(request: SppTextRequest, reason: SppStatusReason) {
            failures += request.generation to reason
            request.sessionOutbox.close()
        }
        override fun beginKeyAction(request: SppKeyActionRequest): Boolean {
            if (current?.generation != request.generation || current?.sessionOutbox !== request.sessionOutbox) return false
            textInFlight = true
            return true
        }
        override fun finishKeyAction(request: SppKeyActionRequest) {
            if (current?.generation == request.generation && current?.sessionOutbox === request.sessionOutbox) {
                textInFlight = false
            }
        }
        override fun failKeyAction(request: SppKeyActionRequest, reason: SppStatusReason) {
            failures += request.generation to reason
            request.sessionOutbox.close()
        }
    }

    @Test fun keyActionDefiniteRejectionPreservesTransportAndSerializesWithText() = runBlocking {
        val owner = Owner()
        val textReq = owner.request().copy(definiteRejection = true).also { owner.current = it }
        val keyReq = SppKeyActionRequest(
            generation = textReq.generation,
            sessionOutbox = textReq.sessionOutbox,
            action = io.github.daoheyan.btyport.protocol.SppProtocol.KEY_ACTION_BACKSPACE,
            count = 2,
            definiteRejection = true,
        )
        val commits = kotlinx.coroutines.channels.Channel<Pair<Byte, Int>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val writer = launch {
            textReq.sessionOutbox.writeTo(object : java.io.OutputStream() {
                override fun write(value: Int) = Unit
                override fun write(bytes: ByteArray) {
                    if (bytes[1] == SppFrameType.KEY_ACTION) {
                        val id = java.nio.ByteBuffer.wrap(bytes, 4, 4).int
                        check(commits.trySend(bytes[1] to id).isSuccess)
                    }
                }
            })
        }
        val sender = SppTextSender(owner)
        try {
            val rejected = async { sender.sendKeyAction(keyReq, 2000) }
            val (type, id) = withTimeout(2000) { commits.receive() }
            assertEquals(SppFrameType.KEY_ACTION, type)
            textReq.sessionOutbox.onKeyActionResult(
                io.github.daoheyan.btyport.protocol.SppProtocol.keyActionResult(id, 1),
            )
            assertEquals(SppDeliveryResult.REJECTED_BEFORE_INJECTION, withTimeout(2000) { rejected.await() })
            assertTrue(owner.failures.isEmpty())
            assertFalse(owner.textInFlight)
            assertTrue(textReq.sessionOutbox.send(SppFrame(SppFrameType.PING, byteArrayOf())))
        } finally {
            textReq.sessionOutbox.close()
            writer.cancelAndJoin()
            commits.close()
        }
    }

    @Test fun sendAndKeyActionDistinguishDeliveredRejectedAndFailedAndParseControl() = runBlocking {
        assertTrue(SppController.isPointerFallbackHidControl("pointer_fallback:hid".toByteArray(Charsets.UTF_8)))
        assertFalse(SppController.isPointerFallbackHidControl("pointer_fallback:spp".toByteArray(Charsets.UTF_8)))
        assertFalse(SppController.isPointerFallbackHidControl("unrelated".toByteArray(Charsets.UTF_8)))

        val owner = Owner()
        val req = owner.request().copy(definiteRejection = true).also { owner.current = it }
        val sent = kotlinx.coroutines.channels.Channel<Pair<Byte, Int>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val writer = launch {
            req.sessionOutbox.writeTo(object : java.io.OutputStream() {
                override fun write(value: Int) = Unit
                override fun write(bytes: ByteArray) {
                    val type = bytes[1]
                    if (type == SppFrameType.TEXT_COMMIT || type == SppFrameType.KEY_ACTION) {
                        val id = java.nio.ByteBuffer.wrap(bytes, 4, 4).int
                        check(sent.trySend(type to id).isSuccess)
                    }
                }
            })
        }
        val sender = SppTextSender(owner)
        try {
            val textDeferred = async { sender.send(req, 2000) }
            val (t1, id1) = withTimeout(2000) { sent.receive() }
            assertEquals(SppFrameType.TEXT_COMMIT, t1)
            req.sessionOutbox.onTextResult(java.nio.ByteBuffer.allocate(5).putInt(id1).put(1.toByte()).array())
            assertEquals(SppDeliveryResult.REJECTED_BEFORE_INJECTION, withTimeout(2000) { textDeferred.await() })

            val okKey = SppKeyActionRequest(
                generation = req.generation,
                sessionOutbox = req.sessionOutbox,
                action = io.github.daoheyan.btyport.protocol.SppProtocol.KEY_ACTION_ENTER,
                count = 1,
                definiteRejection = true,
            )
            val keyDeferred = async { sender.sendKeyAction(okKey, 2000) }
            val (t2, id2) = withTimeout(2000) { sent.receive() }
            assertEquals(SppFrameType.KEY_ACTION, t2)
            req.sessionOutbox.onKeyActionResult(
                io.github.daoheyan.btyport.protocol.SppProtocol.keyActionResult(id2, 0),
            )
            assertEquals(SppDeliveryResult.DELIVERED, withTimeout(2000) { keyDeferred.await() })

            req.sessionOutbox.close()
            assertEquals(SppDeliveryResult.FAILED, sender.sendKeyAction(okKey, 2000))
        } finally {
            req.sessionOutbox.close()
            writer.cancelAndJoin()
            sent.close()
        }
    }

    @Test fun stagedDeadlineScalesWithPayloadBytesUpToMax() {
        assertEquals(90_000L, SppTextDeadlines.stagedMs(1_024))
        assertTrue(SppTextDeadlines.stagedMs(96 * 1024) > 90_000L)
        assertEquals(300_000L, SppTextDeadlines.stagedMs(StagedText.MAX_BYTES))
        assertEquals(305_000L, SppTextDeadlines.CLIENT_MS)
    }
}
