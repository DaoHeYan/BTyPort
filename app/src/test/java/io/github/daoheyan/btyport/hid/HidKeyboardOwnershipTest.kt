package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.input.InputMode
import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.spp.SppDeliveryResult
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class HidKeyboardOwnershipTest {
    @Test fun sppEditKeyKeepsOriginalDestinationAndBoundsChunkSizeWithoutReplay() = runBlocking {
        val sends = mutableListOf<Pair<Byte, Int>>()
        var reports = 0
        var accepted = true
        val sink = object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean { reports++; return true }
        }
        var editKeySender: suspend (Byte, Int) -> SppDeliveryResult = { action, count ->
            sends += action to count
            if (accepted) SppDeliveryResult.DELIVERED else SppDeliveryResult.FAILED
        }
        val sender = HidKeyboardSender(this, sink, { InputMode.SPP }, { false },
            captureSppEditKey = { editKeySender })
        val original = sender.captureInput()
        editKeySender = { _, _ -> error("Old input adopted a replacement destination") }
        assertEquals(SppDeliveryResult.DELIVERED, original.sendEditKey(SppProtocol.KEY_ACTION_BACKSPACE, 1025))
        assertEquals(
            listOf(SppProtocol.KEY_ACTION_BACKSPACE to 1024, SppProtocol.KEY_ACTION_BACKSPACE to 1),
            sends,
        )
        assertEquals(0, reports)
        accepted = false
        assertEquals(SppDeliveryResult.FAILED, original.sendEditKey(SppProtocol.KEY_ACTION_ENTER, 1))
    }
    @Test fun oneCapturedInputRejectsTextSppAndTapAfterDestinationReplacement() = runBlocking {
        var epoch = 0
        var reports = 0
        var spp = 0
        val sink = object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean { reports++; return true }
            override fun captureSession(): HidReportSink {
                val accepted = epoch
                return object : HidReportSink {
                    override fun isCurrent() = accepted == epoch
                    override fun send(reportId: Int, data: ByteArray): Boolean { reports++; return true }
                }
            }
        }
        val sender = HidKeyboardSender(this, sink, { InputMode.SPP }, { spp++; true })
        val accepted = sender.captureInput()
        epoch++
        assertFalse(accepted.sendHid("a"))
        assertEquals(SppDeliveryResult.FAILED, accepted.sendSpp("中文"))
        assertFalse(accepted.tapHid(0x28))
        assertEquals(0, reports)
        assertEquals(0, spp)
    }
    @Test fun cancellingImeOwnerStopsItsQueueWithoutCancellingPhysicalKeys() = runBlocking {
        val imeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray) = true
        }, { InputMode.BIG5 }, { false })
        val started = CompletableDeferred<Unit>()
        var staleRan = false
        var physicalRan = false
        val active = sender.launchInput(ownerScope = imeScope) {
            started.complete(Unit)
            awaitCancellation()
        }
        withTimeout(2000) { started.await() }
        val stale = sender.launchInput(ownerScope = imeScope) { staleRan = true }
        val physical = sender.launchInput { physicalRan = true }
        imeScope.cancel()
        withTimeout(2000) { joinAll(active, stale, physical) }
        assertTrue(active.isCancelled)
        assertTrue(stale.isCancelled)
        assertFalse(staleRan)
        assertTrue(physicalRan)
    }
    @Test fun cleanupCancellationPropagatesAndRetainsTheOriginalReportFailure() = runBlocking {
        val bug = IllegalStateException("Report failed")
        val cancelled = CancellationException("Release cancelled")
        var failed = false
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                if (failed && data.all { it == 0.toByte() }) throw cancelled
                if (data[2] == 5.toByte()) { failed = true; throw bug }
                return true
            }
        }, { InputMode.BIG5 }, { false })
        try {
            sender.suspendSendString("abc")
            fail("Cleanup cancellation must propagate")
        } catch (e: CancellationException) {
            assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it === cancelled })
            assertTrue(cancelled.suppressed.any { original ->
                generateSequence(original) { it.cause }.any { it === bug }
            })
        }
    }

    @Test fun unknownAsciiReportFailurePropagatesAfterReleaseWithoutSendingRemainingText() =
        verifyUnknownReportFailure(InputMode.BIG5, "abc", failCleanup = false)

    @Test fun unknownUnicodeReportFailureIsNotConvertedToOrdinaryRejection() =
        verifyUnknownReportFailure(InputMode.UNICODE, "中", failCleanup = false)

    @Test fun releaseFailureIsSuppressedWithoutReplacingTheOriginalReportError() =
        verifyUnknownReportFailure(InputMode.BIG5, "abc", failCleanup = true)

    private fun verifyUnknownReportFailure(mode: InputMode, text: String, failCleanup: Boolean) = runBlocking {
        val original = IllegalStateException("Unexpected report implementation failure")
        val cleanup = IllegalArgumentException("Unexpected release implementation failure")
        var failed = false
        val reports = mutableListOf<ByteArray>()
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                reports += data.copyOf()
                if (!failed && (data[2] == 5.toByte() || data[0] != 0.toByte())) {
                    failed = true
                    throw original
                }
                if (failed && failCleanup && data.all { it == 0.toByte() }) throw cleanup
                return true
            }
        }, { mode }, { error("Unknown HID error cannot replay over SPP") })
        try {
            sender.suspendSendString(text)
            fail("Unknown implementation errors must propagate")
        } catch (e: IllegalStateException) {
            // Coroutine stack-trace recovery may copy the exception across withContext.
            assertEquals(original.message, e.message)
            assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it === original })
            assertTrue(reports.last().all { it == 0.toByte() })
            assertTrue(reports.none { it[2] == 6.toByte() })
            assertEquals(if (failCleanup) listOf(cleanup) else emptyList(), original.suppressed.toList())
        }
    }

    @Test fun revokedPermissionRemainsARejectedCommandAndStopsFollowingText() = runBlocking {
        val reports = mutableListOf<ByteArray>()
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                reports += data.copyOf()
                if (data[2] == 5.toByte()) throw SecurityException("Permission revoked")
                return true
            }
        }, { InputMode.BIG5 }, { false })
        assertFalse(sender.suspendSendString("abc"))
        assertTrue(reports.last().all { it == 0.toByte() })
        assertTrue(reports.none { it[2] == 6.toByte() })
    }

    @Test fun launchedCommandsRemainInAcceptanceOrderAcrossSuspension() = runBlocking {
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray) = true
        }, { InputMode.BIG5 }, { false })
        val events = mutableListOf<String>()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val first = sender.launchInput {
            events += "first-start"
            firstStarted.complete(Unit)
            releaseFirst.await()
            events += "first-end"
        }
        firstStarted.await()
        val second = sender.launchInput { events += "second" }

        delay(100)
        assertEquals(listOf("first-start"), events)
        releaseFirst.complete(Unit)
        joinAll(first, second)
        assertEquals(listOf("first-start", "first-end", "second"), events)
    }

    @Test fun resetStopsActiveTextAndFreshTextStillWorks() = runBlocking {
        var host = "A"
        val sent = mutableListOf<Pair<String, ByteArray>>()
        val firstKey = CompletableDeferred<Unit>()
        val sink = object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                sent += host to data.copyOf()
                if (data[2] != 0.toByte()) firstKey.complete(Unit)
                return true
            }
        }
        val sender = HidKeyboardSender(this, sink, { InputMode.BIG5 }, { false })
        val sending = launch { sender.suspendSendString("abc") }
        withTimeout(2000) { firstKey.await() }
        sender.resetImmediately()
        host = "B"
        withTimeout(2000) { sending.join() }
        assertTrue(sending.isCancelled)
        assertTrue(sent.none { it.first == "B" })
        assertTrue(sent.last().second.all { it == 0.toByte() })
        sender.suspendSendString("d")
        assertEquals(listOf(7.toByte()), sent.filter { it.first == "B" && it.second[2] != 0.toByte() }.map { it.second[2] })
    }

    @Test fun commandWaitingForMutexIsRejectedBeforeDispatch() = runBlocking {
        val reports = mutableListOf<ByteArray>()
        val sink = object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean { reports += data.copyOf(); return true }
        }
        val sender = HidKeyboardSender(this, sink, { InputMode.BIG5 }, { false })
        var dispatched = false
        val waiting = CompletableDeferred<Unit>()
        HidScope.KeyboardMutex.lock()
        val oldCommand = sender.launchInput {
            waiting.complete(Unit)
            HidScope.KeyboardMutex.withLock {
                sender.ensureInputCurrent()
                dispatched = true // TextInputBridge invokes its SPP/HID dispatcher here.
                sender.suspendSendString("old")
            }
        }
        try {
            withTimeout(2000) { waiting.await() }
            sender.resetImmediately()
        } finally {
            HidScope.KeyboardMutex.unlock()
        }
        withTimeout(2000) { oldCommand.join() }
        assertTrue(oldCommand.isCancelled)
        assertFalse(dispatched)
        assertEquals(1, reports.size)
        assertTrue(reports.single().all { it == 0.toByte() })
    }

    @Test fun targetIsCapturedBeforeQueueingAndInheritedByNestedSends() = runBlocking {
        var host = "A"
        val hosts = mutableListOf<String>()
        val sink = object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean { error("Must use captured destination") }
            override fun captureSession(): HidReportSink {
                val captured = host
                return object : HidReportSink {
                    override fun send(reportId: Int, data: ByteArray): Boolean { hosts += captured; return true }
                }
            }
        }
        val sender = HidKeyboardSender(this, sink, { InputMode.BIG5 }, { false })
        val proceed = CompletableDeferred<Unit>()
        val command = sender.launchInput {
            proceed.await()
            sender.suspendSendString("a")
            sender.suspendTapKey(40)
        }
        host = "B"
        proceed.complete(Unit)
        withTimeout(2000) { command.join() }
        assertFalse(command.isCancelled)
        assertTrue(hosts.isNotEmpty())
        assertEquals(setOf("A"), hosts.toSet())
    }

    @Test fun rejectedReportStopsRemainingTextAndStillReleases() = runBlocking {
        val reports = mutableListOf<ByteArray>()
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                reports += data.copyOf()
                return data[2] != 5.toByte() // Reject b after a was accepted.
            }
        }, { InputMode.BIG5 }, { error("HID command must not replay over SPP") })

        assertFalse(sender.suspendSendString("abc"))
        assertEquals(listOf(4.toByte(), 5.toByte()), reports.filter { it[2] != 0.toByte() }.map { it[2] })
        assertTrue(reports.last().all { it == 0.toByte() })
    }

    @Test fun rejectedTapPressDoesNotBecomeSuccessWhenReleaseIsAccepted() = runBlocking {
        val reports = mutableListOf<ByteArray>()
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                reports += data.copyOf()
                return data[2] == 0.toByte()
            }
        }, { InputMode.BIG5 }, { false })

        assertFalse(sender.suspendTapKey(40))
        assertEquals(listOf(40.toByte(), 0.toByte()), reports.map { it[2] })
    }

    @Test fun sppModeIsRejectedByHidStringSenderWithoutSendingReportsOrFallback() = runBlocking {
        val reports = mutableListOf<ByteArray>()
        val attemptedText = mutableListOf<String>()
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean { reports += data.copyOf(); return true }
        }, { InputMode.SPP }, { attemptedText += it; false })

        assertFalse(sender.suspendSendString("中文later"))
        assertTrue(attemptedText.isEmpty())
        assertTrue(reports.all { it.all { byte -> byte == 0.toByte() } })
    }

    @Test fun queuedTextKeepsModeCapturedBeforeAcceptance() = runBlocking {
        var mode = InputMode.UNICODE_DEC
        var sppAttempts = 0
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray) = true
        }, { mode }, { sppAttempts++; true })
        val firstStarted = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val blocker = sender.launchInput { firstStarted.complete(Unit); proceed.await() }
        firstStarted.await()
        val accepted = sender.captureInput()
        val text = checkNotNull(sender.launchInput {
            HidScope.KeyboardMutex.withLock { accepted.sendHid("中") }
        })
        mode = InputMode.SPP
        proceed.complete(Unit)
        withTimeout(2_000) { joinAll(blocker, text) }
        assertEquals(0, sppAttempts)
    }

    @Test fun mixedTextKeepsModeWhileAsciiPrefixSuspends() = runBlocking {
        var mode = InputMode.UNICODE_DEC
        var sppAttempts = 0
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                if (data[2] == 4.toByte()) mode = InputMode.SPP
                return true
            }
        }, { mode }, { sppAttempts++; false })

        assertTrue(sender.suspendSendString("a中"))
        assertEquals(InputMode.SPP, mode)
        assertEquals(0, sppAttempts)
    }

    @Test fun capturedSppFallbackCannotRedirectQueuedTextToNewDestination() = runBlocking {
        var destination = "A"
        val attempts = mutableListOf<String>()
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray) = true
        }, { InputMode.SPP }, { error("Use accepted fallback") }, captureSppFallback = {
            val acceptedDestination = destination
            val send: suspend (String) -> SppDeliveryResult = {
                attempts += acceptedDestination
                if (acceptedDestination == destination) SppDeliveryResult.DELIVERED else SppDeliveryResult.FAILED
            }
            send
        })
        val accepted = sender.captureInput()
        destination = "B"

        assertFalse(accepted.sendHid("中文"))
        assertTrue(attempts.isEmpty())
        assertEquals(SppDeliveryResult.FAILED, accepted.sendSpp("中文"))
        assertEquals(listOf("A"), attempts)
    }

    @Test fun destinationValidityIsCheckedBeforeSppOnlyCommandRuns() = runBlocking {
        var current = true
        val sink = object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray) = true
            override fun captureSession(): HidReportSink = object : HidReportSink {
                override fun send(reportId: Int, data: ByteArray) = true
                override fun isCurrent() = current
            }
        }
        val sender = HidKeyboardSender(this, sink, { InputMode.SPP }, { error("Stale SPP must not execute") })
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val command = sender.launchInput {
            started.complete(Unit)
            proceed.await()
            sender.ensureInputCurrent()
            sender.suspendSendString("中文")
        }
        started.await()
        current = false
        proceed.complete(Unit)
        withTimeout(2_000) { command.join() }
        assertTrue(command.isCancelled)
    }
}
