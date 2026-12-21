package io.github.daoheyan.btyport.connection

import io.github.daoheyan.btyport.connection.HidReconnectSchedule.Work
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class HidReconnectScheduleTest {
    private val clock = ManualClock()
    private val owners = SessionOwner()
    private val errors = mutableListOf<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined +
        CoroutineExceptionHandler { _, error -> errors += error })
    private val schedule = HidReconnectSchedule(scope, owners, { clock.now }, clock::wait)

    @After fun stop() {
        schedule.cancelAll()
        clock.advanceBy(100_000)
        scope.cancel()
    }

    @Test fun overlappingPoliciesUseOneDeadlineAndKeepTheirOriginalDueTimes() {
        val events = mutableListOf<Pair<Work, Long>>()
        fun add(work: Work, ms: Long) = schedule.schedule(work, ms) { events += work to clock.now }
        add(Work.STATE_WATCHDOG, 30_000)
        add(Work.AUTO_RECONNECT, 3_000)
        add(Work.HID_POLL, 500)
        add(Work.ACL_READY, 250)
        assertEquals(1, clock.pendingCount)
        clock.advanceBy(30_000)
        assertEquals(listOf(Work.ACL_READY to 250L, Work.HID_POLL to 500L,
            Work.AUTO_RECONNECT to 3_000L, Work.STATE_WATCHDOG to 30_000L), events)
        assertEquals(0, clock.pendingCount)
        assertTrue(errors.isEmpty())
    }

    @Test fun cancellingAnEarlierWaitDoesNotRestartAnotherWorkItemsFullInterval() {
        var polledAt = -1L
        schedule.schedule(Work.HID_POLL, 500) { polledAt = clock.now }
        schedule.schedule(Work.ACL_READY, 250) { fail("Cancelled ACL work fired") }
        clock.advanceBy(200)
        schedule.cancel(Work.ACL_READY)
        assertEquals(1, clock.pendingCount)
        clock.advanceBy(299)
        assertEquals(-1L, polledAt)
        clock.advanceBy(1)
        assertEquals(500L, polledAt)
    }

    @Test fun aResumedCancelledDeadlineCannotFireOrShortenItsReplacement() {
        clock.ignoreCancellation = true
        val events = mutableListOf<String>()
        schedule.schedule(Work.STATE_WATCHDOG, 500) { events += "old" }
        clock.advanceBy(200)
        schedule.schedule(Work.STATE_WATCHDOG, 500) { events += "new" }
        clock.advanceBy(300)
        assertTrue(events.isEmpty())
        clock.advanceBy(199)
        assertTrue(events.isEmpty())
        clock.advanceBy(1)
        assertEquals(listOf("new"), events)
    }

    @Test fun oneDueCallbackCanCancelAnotherWorkDueAtTheSameTime() {
        val events = mutableListOf<String>()
        schedule.schedule(Work.HID_POLL, 500) {
            events += "connected"
            schedule.cancel(Work.STATE_WATCHDOG)
        }
        schedule.schedule(Work.STATE_WATCHDOG, 500) { events += "stuck" }
        clock.advanceBy(500)
        assertEquals(listOf("connected"), events)
        assertEquals(0, clock.pendingCount)
    }

    @Test fun workCanReentrantlyRescheduleItselfWithoutBeingRemovedByOldCompletion() {
        val events = mutableListOf<Long>()
        fun poll() {
            schedule.schedule(Work.HID_POLL, 500) {
                events += clock.now
                if (events.size < 3) poll()
            }
        }
        poll()
        clock.advanceBy(1_500)
        assertEquals(listOf(500L, 1_000L, 1_500L), events)
        assertEquals(0, clock.pendingCount)
    }

    @Test fun completedTicketCannotPublishALatePlatformResult() {
        lateinit var ticket: HidReconnectSchedule.Ticket
        schedule.schedule(Work.HID_POLL, 500) { ticket = it }
        clock.advanceBy(500)
        assertFalse(schedule.runIfCurrent(ticket) { fail("Completed query result applied") })
    }

    @Test fun cancellationDuringABlockedQueryDoesNotWaitOrOverwriteTheNewTarget() {
        val started = CountDownLatch(1)
        val finishQuery = CountDownLatch(1)
        var oldResultApplied = false
        var newResultApplied = false
        schedule.schedule(Work.HID_POLL, 500) { ticket ->
            started.countDown()
            check(finishQuery.await(5, TimeUnit.SECONDS))
            schedule.runIfCurrent(ticket) { oldResultApplied = true }
        }
        val queryThread = Thread { clock.advanceBy(500) }
        queryThread.start()
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            schedule.cancelAll()
            schedule.schedule(Work.HID_POLL, 500) { newResultApplied = true }
        } finally {
            finishQuery.countDown()
            queryThread.join(5_000)
        }
        assertFalse(queryThread.isAlive)
        assertFalse(oldResultApplied)
        clock.advanceBy(499)
        assertFalse(newResultApplied)
        clock.advanceBy(1)
        assertTrue(newResultApplied)
        assertTrue(errors.isEmpty())
    }

    @Test fun shutdownCancelsEveryWorkTypeEvenIfTheirOldWaitsResume() {
        clock.ignoreCancellation = true
        val events = mutableListOf<Work>()
        Work.entries.forEach { work -> schedule.schedule(work, 500) { events += work } }
        schedule.cancelAll()
        clock.advanceBy(30_000)
        assertTrue(events.isEmpty())
        assertEquals(0, clock.pendingCount)
    }

    @Test fun anUnexpectedCallbackErrorIsReportedAndDoesNotStrandOtherDeadlines() {
        val error = IllegalStateException("Unexpected platform bug")
        var laterWorkRan = false
        schedule.schedule(Work.HID_POLL, 500) { throw error }
        schedule.schedule(Work.STATE_WATCHDOG, 1_000) { laterWorkRan = true }
        clock.advanceBy(1_000)
        assertEquals(listOf(error), errors)
        assertTrue(laterWorkRan)
        assertEquals(0, clock.pendingCount)
    }

    @Test fun anAlreadyDueActionIsQueuedUntilItsSchedulingTransitionCompletes() {
        val queue = ArrayDeque<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        }
        val queuedScope = CoroutineScope(SupervisorJob() + dispatcher)
        val queuedSchedule = HidReconnectSchedule(queuedScope, owners, { 0L }, { })
        var inTransition = true
        var queryRan = false
        try {
            owners.runCurrent {
                queuedSchedule.schedule(Work.HID_POLL, 0) {
                    assertFalse("Query ran inside the scheduling transition", inTransition)
                    queryRan = true
                }
                assertFalse(queryRan)
            }
            inTransition = false
            while (queue.isNotEmpty()) queue.removeFirst().run()
            assertTrue(queryRan)
        } finally { queuedSchedule.cancelAll(); queuedScope.cancel() }
    }

    @Test fun timeSpentWaitingForMainDispatchCountsTowardTheOriginalDeadline() {
        for ((dispatchAt, expectedWait) in listOf(200L to 300L, 600L to 0L)) {
            val queue = ArrayDeque<Runnable>()
            val dispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
            }
            var now = 0L
            var waited = -1L
            var queryRan = false
            val queuedScope = CoroutineScope(SupervisorJob() + dispatcher)
            val queuedSchedule = HidReconnectSchedule(queuedScope, owners, { now }, { ms ->
                waited = ms
                now += ms
            })
            try {
                queuedSchedule.schedule(Work.HID_POLL, 500) { queryRan = true }
                now = dispatchAt // Main was busy; the scheduled coroutine has not started yet.
                while (queue.isNotEmpty()) queue.removeFirst().run()
                assertEquals(expectedWait, waited)
                assertTrue(queryRan)
            } finally { queuedSchedule.cancelAll(); queuedScope.cancel() }
        }
    }

    /** Real coroutine suspensions, monotonic virtual time; no sleeps or Android stubs. */
    private class ManualClock {
        private data class Waiter(val due: Long, val signal: CompletableDeferred<Unit>)
        private val lock = Any()
        private val waiters = mutableListOf<Waiter>()
        @Volatile var now = 0L
            private set
        var ignoreCancellation = false
        val pendingCount: Int get() = synchronized(lock) { waiters.size }
        suspend fun wait(ms: Long) {
            val entry = synchronized(lock) {
                Waiter(now + ms, CompletableDeferred()).also { waiters += it }
            }
            try {
                if (ignoreCancellation) withContext(NonCancellable) { entry.signal.await() }
                else entry.signal.await()
            } finally { synchronized(lock) { waiters.remove(entry) } }
        }
        fun advanceBy(ms: Long) {
            val end = now + ms
            while (true) {
                val next = synchronized(lock) {
                    waiters.minByOrNull { it.due }?.takeIf { it.due <= end }?.also {
                        waiters.remove(it)
                        now = it.due
                    }
                } ?: break
                next.signal.complete(Unit)
            }
            now = end
        }
    }
}
