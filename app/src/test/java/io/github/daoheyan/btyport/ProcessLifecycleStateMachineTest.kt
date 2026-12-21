package io.github.daoheyan.btyport

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProcessLifecycleStateMachineTest {
    @Test fun runningGenerationCannotSurviveClosingOrRestart() {
        val machine = ProcessLifecycleStateMachine()
        assertNull(machine.runningGeneration())
        assertNull(machine.readyGeneration())
        assertTrue(machine.requestRunning())
        val original = checkNotNull(machine.runningGeneration())
        assertNull(machine.readyGeneration())
        assertTrue(machine.markInitialized(original))
        assertEquals(original, machine.readyGeneration())

        val closing = machine.beginShutdown() as ProcessLifecycleStateMachine.ShutdownDecision.Closing
        assertNull(machine.runningGeneration())
        assertNull(machine.readyGeneration())
        assertFalse(machine.isAcceptingCommands())
        assertTrue(machine.isClosing())
        assertFalse(machine.isRunning())

        assertFalse(machine.requestRunning())
        assertEquals(
            ProcessLifecycleStateMachine.FinishAction.RESTART,
            machine.finishShutdown(closing.closingGeneration, closing.cleanupToken),
        )
        val restarted = checkNotNull(machine.runningGeneration())
        assertTrue(restarted > original)
        assertTrue(machine.isAcceptingCommands())
        assertFalse(machine.isClosing())
        assertFalse(machine.isRunning())
        assertTrue(machine.markInitialized(restarted))
        assertEquals(restarted, machine.readyGeneration())
    }

    @Test fun restartDuringClosingWaitsForCleanupFinish() {
        val machine = ProcessLifecycleStateMachine()
        assertTrue(machine.requestRunning())
        assertTrue(machine.markInitialized())
        val closing = machine.beginShutdown() as ProcessLifecycleStateMachine.ShutdownDecision.Closing

        assertFalse("A start during cleanup must only record restart intent", machine.requestRunning())
        assertFalse(machine.isRunning())
        assertFalse(machine.isAcceptingCommands())
        assertEquals(
            ProcessLifecycleStateMachine.FinishAction.RESTART,
            machine.finishShutdown(closing.closingGeneration, closing.cleanupToken),
        )
        assertTrue(machine.isAcceptingCommands())
        assertFalse(machine.isRunning())
        assertTrue(machine.markInitialized())
        assertTrue(machine.isRunning())
    }

    @Test fun staleFinishCannotStopNewGeneration() {
        val machine = ProcessLifecycleStateMachine()
        assertTrue(machine.requestRunning())
        assertTrue(machine.markInitialized())
        val closing = machine.beginShutdown() as ProcessLifecycleStateMachine.ShutdownDecision.Closing
        assertFalse(machine.requestRunning())
        assertEquals(
            ProcessLifecycleStateMachine.FinishAction.RESTART,
            machine.finishShutdown(closing.closingGeneration, closing.cleanupToken),
        )
        assertEquals(
            ProcessLifecycleStateMachine.FinishAction.STALE,
            machine.finishShutdown(closing.closingGeneration),
        )
        assertTrue(machine.isAcceptingCommands())
        assertTrue(machine.markInitialized())
        assertTrue(machine.isRunning())
    }

    @Test fun externalStopDuringClosingCancelsDeferredRestart() {
        val machine = ProcessLifecycleStateMachine()
        assertTrue(machine.requestRunning())
        assertTrue(machine.markInitialized())
        val closing = machine.beginShutdown() as ProcessLifecycleStateMachine.ShutdownDecision.Closing
        assertFalse(machine.requestRunning())
        machine.cancelRestartIfClosing()

        assertEquals(
            ProcessLifecycleStateMachine.FinishAction.STOP,
            machine.finishShutdown(closing.closingGeneration, closing.cleanupToken),
        )
        assertTrue(machine.isStoppedAt(closing.closingGeneration))
        assertFalse(machine.isRunning())
        assertTrue("Process runtime may be started again later", machine.requestRunning())
    }

    @Test fun uninitializedRunStopsLocallyWithoutAcquiringCleanupAndAllowsLaterRestart() {
        val waiter = Any()
        val machine = ProcessLifecycleStateMachine()
        val token = machine.beginCleanup()
        assertTrue(machine.requestRunning())
        var resumed = false
        assertFalse(machine.runOrDefer(waiter, { resumed = true }, { fail("Cleanup is active") }))
        machine.deferConnect("AA:BB:CC:DD:EE:01")

        val decision = machine.beginShutdown(waiter)
        assertTrue(decision is ProcessLifecycleStateMachine.ShutdownDecision.StoppedBeforeInit)
        assertEquals(ProcessLifecycleStateMachine.ShutdownDecision.Ignored, machine.beginShutdown(waiter))
        assertEquals(ProcessLifecycleStateMachine.Pending(), machine.takePending())
        machine.finishCleanup(token)
        assertFalse(resumed)

        assertTrue(machine.requestRunning())
        assertTrue(machine.isAcceptingCommands())
    }

    @Test fun repeatedShutdownDuringOwnedCleanupDoesNotStopDeferredRestart() {
        val machine = ProcessLifecycleStateMachine()
        assertTrue(machine.requestRunning())
        assertTrue(machine.markInitialized())
        val closing = machine.beginShutdown() as ProcessLifecycleStateMachine.ShutdownDecision.Closing
        assertFalse(machine.requestRunning())

        assertEquals(ProcessLifecycleStateMachine.ShutdownDecision.Ignored, machine.beginShutdown())
        assertEquals(
            ProcessLifecycleStateMachine.FinishAction.RESTART,
            machine.finishShutdown(closing.closingGeneration, closing.cleanupToken),
        )
    }

    @Test fun anotherInitializationCannotRunBeforeClosingCleanupReturns() {
        val barrier = ProcessLifecycleStateMachine()
        assertTrue(barrier.requestRunning())
        assertTrue(barrier.markInitialized())
        val closing = barrier.beginShutdown() as ProcessLifecycleStateMachine.ShutdownDecision.Closing
        assertFalse(barrier.requestRunning())
        val releasePlatformCall = CountDownLatch(1)
        val initialized = CountDownLatch(1)
        val cleanupThread = Thread {
            releasePlatformCall.await(2, TimeUnit.SECONDS)
            barrier.finishShutdown(closing.closingGeneration, closing.cleanupToken)
        }.also { it.start() }
        try {
            assertFalse(barrier.runOrDefer(Any(), { initialized.countDown() }, { fail("Old cleanup still owns the platform") }))
            assertFalse(initialized.await(20, TimeUnit.MILLISECONDS))
            releasePlatformCall.countDown()
            assertTrue(initialized.await(1, TimeUnit.SECONDS))
        } finally {
            releasePlatformCall.countDown()
            cleanupThread.join(1_000)
        }
    }

    @Test fun deadlineOrDuplicateCompletionCannotReleaseOtherCleanup() {
        val barrier = ProcessLifecycleStateMachine()
        val blockedCleanup = barrier.beginCleanup()
        val otherCleanup = barrier.beginCleanup()
        var initialized = 0
        val owner = Any()
        assertFalse(barrier.runOrDefer(owner, { initialized++ }, { fail("Cleanup is active") }))
        barrier.finishCleanup(otherCleanup)
        barrier.finishCleanup(otherCleanup)
        assertEquals(0, initialized)

        barrier.finishCleanup(blockedCleanup)
        assertEquals(1, initialized)
    }

    @Test fun postedResumeRechecksIfAnotherCleanupBegan() {
        val barrier = ProcessLifecycleStateMachine()
        val first = barrier.beginCleanup()
        val posted = ArrayDeque<() -> Unit>()
        val owner = Any()
        var initialized = 0
        lateinit var initialize: () -> Unit
        initialize = {
            barrier.runOrDefer(owner, { posted += initialize }, { initialized++ })
        }
        initialize()
        barrier.finishCleanup(first)
        val second = barrier.beginCleanup()
        posted.removeFirst().invoke()
        assertEquals(0, initialized)
        barrier.finishCleanup(second)
        posted.removeFirst().invoke()
        assertEquals(1, initialized)
    }

    @Test fun cleanupCannotEnterBetweenAdmissionAndInitialization() {
        val barrier = ProcessLifecycleStateMachine()
        val initializationEntered = CountDownLatch(1)
        val releaseInitialization = CountDownLatch(1)
        val cleanupEntered = CountDownLatch(1)
        val initializer = Thread {
            barrier.runOrDefer(Any(), {}, {
                initializationEntered.countDown()
                releaseInitialization.await(2, TimeUnit.SECONDS)
            })
        }.also { it.start() }
        assertTrue(initializationEntered.await(1, TimeUnit.SECONDS))
        val cleaner = Thread {
            val token = barrier.beginCleanup()
            cleanupEntered.countDown()
            barrier.finishCleanup(token)
        }.also { it.start() }
        try {
            assertFalse(cleanupEntered.await(20, TimeUnit.MILLISECONDS))
            releaseInitialization.countDown()
            assertTrue(cleanupEntered.await(1, TimeUnit.SECONDS))
        } finally {
            releaseInitialization.countDown()
            initializer.join(1_000)
            cleaner.join(1_000)
        }
    }

    @Test fun pendingIntentTracksLatestTargetModeAndAutoPairUntilTakenOrCleared() {
        val machine = ProcessLifecycleStateMachine()
        machine.deferConnect("old")
        assertTrue(machine.deferTouchpadMode(ptp = true, currentMode = false))
        assertFalse(machine.deferTouchpadMode(ptp = true, currentMode = false))
        machine.deferConnect("new")
        assertEquals(
            ProcessLifecycleStateMachine.Pending(target = "new", touchpadMode = true, disableAutoPair = false),
            machine.takePending(),
        )
        assertEquals(ProcessLifecycleStateMachine.Pending(), machine.takePending())

        machine.deferDisconnect(disableAutoPair = true, nextTargetAddress = "next")
        assertEquals(
            ProcessLifecycleStateMachine.Pending(target = "next", touchpadMode = null, disableAutoPair = true),
            machine.takePending(),
        )
        assertEquals(ProcessLifecycleStateMachine.Pending(), machine.takePending())
    }

    @Test fun statusQueriesDoNotBlockWhileInitializationHoldsStateMachineLock() {
        val machine = ProcessLifecycleStateMachine()
        assertTrue(machine.requestRunning())
        val initializationEntered = CountDownLatch(1)
        val releaseInitialization = CountDownLatch(1)
        val initializer = Thread {
            machine.runOrDefer(Any(), {}, {
                initializationEntered.countDown()
                releaseInitialization.await(2, TimeUnit.SECONDS)
            })
        }.also { it.start() }
        assertTrue(initializationEntered.await(1, TimeUnit.SECONDS))

        val queried = CountDownLatch(1)
        val reader = Thread {
            assertTrue(machine.isAcceptingCommands())
            assertFalse(machine.isRunning())
            assertNotNull(machine.runningGeneration())
            assertNull(machine.readyGeneration())
            assertFalse(machine.isStoppedAt(0L))
            queried.countDown()
        }.also { it.start() }
        try {
            assertTrue("Status queries must read lock-free snapshot during blocked init",
                queried.await(200, TimeUnit.MILLISECONDS))
        } finally {
            releaseInitialization.countDown()
            initializer.join(1_000)
            reader.join(1_000)
        }
    }
}
