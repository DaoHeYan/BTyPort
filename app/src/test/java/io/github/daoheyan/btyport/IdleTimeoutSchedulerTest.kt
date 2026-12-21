package io.github.daoheyan.btyport

import android.os.Handler
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class IdleTimeoutSchedulerTest {
    private val handler = Handler(Looper.getMainLooper())
    private var running = true
    private var keep = false
    private var expired = 0
    private lateinit var scheduler: IdleTimeoutScheduler
    private val idle = Runnable { if (scheduler.canExpire()) expired++ }

    @Before fun setup() {
        Handler.reset()
        scheduler = IdleTimeoutScheduler(handler, idle, { running }, { keep })
    }

    @After fun cleanup() = Handler.reset()

    @Test fun enablingCancelsPendingTimeoutAndDisablingStartsAFullNewDeadline() {
        scheduler.reset()
        Handler.advanceBy(179_999)
        keep = true
        scheduler.reset()
        assertEquals(0, Handler.pendingCount())
        Handler.advanceBy(300_000)
        assertEquals(0, expired)

        keep = false
        scheduler.reset()
        Handler.advanceBy(179_999)
        assertEquals(0, expired)
        Handler.advanceBy(1)
        assertEquals(1, expired)
    }

    @Test fun repeatedInputWhileEnabledNeverSchedulesIdle() {
        keep = true
        repeat(3) { scheduler.reset() }
        assertEquals(0, Handler.pendingCount())
        assertFalse(scheduler.canExpire())
        // The callback guard also handles a callback already removed from the queue.
        idle.run()
        assertEquals(0, expired)
    }

    @Test fun stoppedServiceCannotRearmAndRepeatedResetsOnlyLeaveOneTimeout() {
        scheduler.reset()
        scheduler.reset()
        assertEquals(1, Handler.pendingCount())
        running = false
        scheduler.reset()
        assertEquals(0, Handler.pendingCount())
        assertFalse(scheduler.canExpire())
        running = true
        assertTrue(scheduler.canExpire())
    }
}
