package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.input.InputMode
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class HidKeyboardCancellationTest {
    @Test fun cancelledTapReleasesOriginalDestination() = verifyCancellation(tap = true)
    @Test fun cancelledAsciiReleasesWithoutSendingRemainingCharacters() = verifyCancellation()
    @Test fun rejectedCleanupDoesNotTurnCancellationIntoSuccess() = verifyCancellation(releaseAccepted = false)
    @Test fun cleanupBugIsSuppressedOnOriginalCancellation() =
        verifyCancellation(releaseFailure = IllegalStateException("Release implementation failed"))
    @Test fun cleanupCancellationPreservesOriginalCancellation() =
        verifyCancellation(releaseFailure = CancellationException("Release cancelled"))

    private fun verifyCancellation(
        tap: Boolean = false,
        releaseAccepted: Boolean = true,
        releaseFailure: Exception? = null,
    ) = runBlocking {
        val reports = mutableListOf<ByteArray>()
        val cancelled = CancellationException("Caller cancelled after DOWN")
        var original: CancellationException? = null
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner)
        lateinit var command: Job
        var down = false
        val sender = HidKeyboardSender(scope, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                assertTrue("Cleanup must retain keyboard serialization", HidScope.KeyboardMutex.isLocked)
                reports += data.copyOf()
                if (data[2] != 0.toByte()) { down = true; command.cancel(cancelled) }
                else if (down) {
                    if (releaseFailure != null) throw releaseFailure
                    return releaseAccepted
                }
                return true
            }
        }, { InputMode.BIG5 }, { error("Must not replay") })
        try {
            command = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    HidScope.KeyboardMutex.withLock {
                        if (tap) sender.suspendTapKey(40) else sender.suspendSendString("abc")
                    }
                } catch (e: CancellationException) { original = e; throw e }
            }
            command.start()
            withTimeout(2000) { command.join() }
            assertTrue(command.isCancelled)
            assertEquals(listOf(if (tap) 40.toByte() else 4.toByte()), reports.filter { it[2] != 0.toByte() }.map { it[2] })
            assertTrue(reports.last().all { it == 0.toByte() })
            assertTrue(generateSequence<Throwable>(original) { it.cause }.any { it === cancelled })
            if (releaseFailure != null) assertTrue(generateSequence<Throwable>(original) { it.cause }.flatMap { it.suppressed.asSequence() }.any {
                generateSequence(it) { it.cause }.any { cause -> cause === releaseFailure }
            })
            assertFalse(HidScope.KeyboardMutex.isLocked)
        } finally { owner.cancelAndJoin() }
    }

    @Test fun publicUiTapAndReturnedTextJobBothReleaseOnCancellation() = runBlocking {
        for (tap in listOf(true, false)) {
            val owner = SupervisorJob()
            val reports = Collections.synchronizedList(mutableListOf<ByteArray>())
            val sender = HidKeyboardSender(CoroutineScope(owner), object : HidReportSink {
                override fun send(reportId: Int, data: ByteArray): Boolean {
                    reports += data.copyOf()
                    if (data[2] != 0.toByte()) owner.children.single().cancel()
                    return true
                }
            }, { InputMode.BIG5 }, { false })
            try {
                if (tap) {
                    sender.tapKey(40)
                } else {
                    val accepted = sender.captureInput()
                    sender.launchInput { HidScope.KeyboardMutex.withLock { accepted.sendHid("abc") } }
                }
                val commands = owner.children.toList()
                withTimeout(2000) { commands.joinAll() }
                assertTrue(reports.last().all { it == 0.toByte() })
                assertEquals(1, reports.count { it[2] != 0.toByte() })
            } finally { owner.cancelAndJoin() }
        }
    }

    @Test fun cancellationWhileWaitingForKeyboardMutexDoesNotSubmitReports() = runBlocking {
        val reports = mutableListOf<ByteArray>()
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean { reports += data.copyOf(); return true }
        }, { InputMode.BIG5 }, { false })
        HidScope.KeyboardMutex.lock()
        try {
            val accepted = sender.captureInput()
            val queued = sender.launchInput { HidScope.KeyboardMutex.withLock { accepted.sendHid("queued") } }
            checkNotNull(queued).cancelAndJoin()
        }
        finally { HidScope.KeyboardMutex.unlock() }
        assertTrue(reports.isEmpty())
    }

    @Test fun resetAndSameAddressReplacementRejectOldCleanup() = runBlocking {
        for (reset in listOf(true, false)) {
            var epoch = 1
            val reports = mutableListOf<Pair<Int, ByteArray>>()
            val owner = SupervisorJob()
            val scope = CoroutineScope(owner)
            lateinit var sender: HidKeyboardSender
            lateinit var command: Job
            val sink = object : HidReportSink {
                override fun send(reportId: Int, data: ByteArray): Boolean {
                    reports += epoch to data.copyOf()
                    return true
                }
                override fun captureSession(): HidReportSink {
                    val acceptedEpoch = epoch
                    return object : HidReportSink {
                        override fun isCurrent() = epoch == acceptedEpoch
                        override fun send(reportId: Int, data: ByteArray): Boolean {
                            reports += acceptedEpoch to data.copyOf()
                            if (data[2] != 0.toByte()) {
                                if (reset) sender.resetImmediately()
                                epoch++
                                command.cancel()
                            }
                            return true
                        }
                    }
                }
            }
            sender = HidKeyboardSender(scope, sink, { InputMode.BIG5 }, { false })
            try {
                command = scope.launch(start = CoroutineStart.LAZY) { sender.suspendTapKey(40) }
                command.start()
                withTimeout(2000) { command.join() }
                assertTrue(command.isCancelled)
                assertTrue(reports.all { it.first == 1 })
                assertEquals(if (reset) 2 else 1, reports.size)
            } finally { owner.cancelAndJoin() }
        }
    }

    @Test fun suspendTapKeyRetriesReleaseWhenUpReturnsFalse() = runBlocking {
        val reports = Collections.synchronizedList(mutableListOf<ByteArray>())
        var firstUpRejected = false
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                reports += data.copyOf()
                if (data.all { it == 0.toByte() } && !firstUpRejected) {
                    firstUpRejected = true
                    return false
                }
                return true
            }
        }, { InputMode.BIG5 }, { false })
        val result = sender.suspendTapKey(42)
        assertFalse("First UP rejection must preserve pressed && released return semantics", result)
        assertEquals(1, reports.count { it[2] == 42.toByte() })
        assertEquals(4, reports.count { it.all { b -> b == 0.toByte() } })
    }

    @Test fun suspendTapKeyDoesNotRetryReleaseWhenDownReturnsFalse() = runBlocking {
        val reports = Collections.synchronizedList(mutableListOf<ByteArray>())
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                reports += data.copyOf()
                return data[2] != 42.toByte()
            }
        }, { InputMode.BIG5 }, { false })
        assertFalse(sender.suspendTapKey(42))
        assertEquals(1, reports.count { it[2] == 42.toByte() })
        assertEquals(1, reports.count { it.all { b -> b == 0.toByte() } })
    }

    @Test fun suspendSendStringRetriesReleaseWhenReportReturnsFalse() = runBlocking {
        val reports = Collections.synchronizedList(mutableListOf<ByteArray>())
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                reports += data.copyOf()
                return data[2] == 0.toByte()
            }
        }, { InputMode.BIG5 }, { false })
        assertFalse(sender.suspendSendString("a"))
        assertEquals(1, reports.count { it[2] != 0.toByte() })
        // Pre-text settle all-up + 3 retry all-up reports on failure.
        assertEquals(4, reports.count { it.all { b -> b == 0.toByte() } })
    }
}
