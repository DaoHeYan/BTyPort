package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.hid.*
import io.github.daoheyan.btyport.spp.SppMouseSink
import io.github.daoheyan.btyport.state.SppSessionId
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Collections

class OrderedMouseSinkTest {
    @Test fun failureAndReopenCannotReviveHeldGestureButOldUpStillReleases() = runBlocking {
        val gate = InputSessionGate()
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        keyboard.setInputAdmission(gate::captureNavigationPermit)
        val pointer = HidMouseSender(this, destination)
        val original = gate.capture()
        val accepted = gate.captureNavigationPermit()
        val ordered = OrderedMouseSink(pointer.captureSession(), gate::advanceForNavigation,
            enqueue = { release, command -> keyboard.launchInput(release = release) { command() } },
            isAccepted = accepted)
        ordered.update(0, 0, true, false, 0)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        gate.fail(original)
        gate.reopen()
        assertFalse(ordered.isCurrent())
        ordered.update(5, 0, true, false, 0)
        ordered.update(0, 0, false, false, 0)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertEquals(listOf(1, 0), destination.reports.map { it[0].toInt() })
    }

    private class Destination : HidReportSink {
        var epoch = 0
        val reports = Collections.synchronizedList(mutableListOf<ByteArray>())
        override fun send(reportId: Int, data: ByteArray): Boolean { reports += data.copyOf(); return true }
        override fun captureSession(): HidReportSink {
            val original = epoch
            return object : HidReportSink {
                override fun isCurrent() = original == epoch
                override fun send(reportId: Int, data: ByteArray) = this@Destination.send(reportId, data)
            }
        }
    }

    @Test fun clickFinishesDownUpBeforeFollowingTextStarts() = runBlocking {
        val gate = InputSessionGate()
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        keyboard.setInputAdmission(gate::captureNavigationPermit)
        val pointer = HidMouseSender(this, destination)
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        keyboard.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        val ordered = OrderedMouseSink(pointer.captureSession(), gate::advanceForNavigation,
            enqueue = { release, command -> keyboard.launchInput(release = release) { command() } })
        ordered.click(true)
        var following = false
        keyboard.launchInput {
            assertEquals(listOf(1, 0), destination.reports.map { it[0].toInt() })
            following = true
        }
        delay(20)
        assertTrue(destination.reports.isEmpty())
        receipt.complete(Unit)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertTrue(following)
    }

    @Test fun dragMovesAndUpRemainBehindTextAndBeforeFreshText() = runBlocking {
        val gate = InputSessionGate()
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        keyboard.setInputAdmission(gate::captureNavigationPermit)
        val pointer = HidMouseSender(this, destination)
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        keyboard.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        var resets = 0
        val ordered = OrderedMouseSink(pointer.captureSession(), { gate.advanceForNavigation(); resets++ },
            enqueue = { release, command -> keyboard.launchInput(release = release) { command() } })
        ordered.update(0, 0, true, false, 0)
        ordered.update(5, 0, true, false, 0)
        ordered.update(0, 0, false, false, 0)
        keyboard.launchInput {
            assertEquals(listOf(1, 1, 0), destination.reports.map { it[0].toInt() })
            assertEquals(5, destination.reports[1][1].toInt())
        }
        assertEquals(1, resets)
        assertTrue(destination.reports.isEmpty())
        receipt.complete(Unit)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
    }

    @Test fun pureMovementIsImmediateButMovementAfterPendingClickKeepsOrder() = runBlocking {
        val events = mutableListOf<String>()
        val queue = mutableListOf<suspend () -> Unit>()
        var pending = false
        val delegate = object : MouseSink {
            override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) { events += "move:$dx" }
            override fun click(left: Boolean) { events += "click" }
        }
        val first = OrderedMouseSink(delegate, { events += "reset" },
            { _, command -> pending = true; queue += command }, { pending })
        val later = OrderedMouseSink(delegate, { events += "reset-later" },
            { _, command -> queue += command }, { pending })
        first.update(1, 0, false, false, 0)
        first.click(true)
        later.update(2, 0, false, false, 0)
        assertEquals(listOf("move:1", "reset"), events)
        queue.forEach { it() }
        assertEquals(listOf("move:1", "reset", "click", "move:2"), events)
    }

    @Test fun rejectedTextSkipsClickAndNewTextButKeepsSafeRelease() = runBlocking {
        val gate = InputSessionGate()
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        keyboard.setInputAdmission(gate::captureNavigationPermit)
        val pointer = HidMouseSender(this, destination)
        val original = gate.capture()
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        keyboard.launchInput { started.complete(Unit); receipt.await(); gate.fail(original) }
        started.await()
        val ordered = OrderedMouseSink(pointer.captureSession(), gate::advanceForNavigation,
            enqueue = { release, command -> keyboard.launchInput(release = release) { command() } })
        ordered.click(true)
        ordered.releaseSession()
        var text = false
        keyboard.launchInput { text = true }
        receipt.complete(Unit)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertFalse(text)
        assertTrue(destination.reports.all { it[0] == 0.toByte() })
    }

    @Test fun queuedClickAndCleanupNeverAdoptNewDestination() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val pointer = HidMouseSender(this, destination)
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        keyboard.launchInput { started.complete(Unit); receipt.await() }
        started.await()
        val ordered = OrderedMouseSink(pointer.captureSession(), {},
            enqueue = { release, command -> keyboard.launchInput(release = release) { command() } })
        ordered.click(true)
        destination.epoch++
        ordered.releaseSession()
        receipt.complete(Unit)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertTrue(destination.reports.isEmpty())
    }

    @Test fun freshPointerGestureWorksAfterFailedImeWhileAwaitingReopen() = runBlocking {
        val gate = InputSessionGate()
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        keyboard.setInputAdmission(gate::captureNavigationPermit)
        val pointer = HidMouseSender(this, destination)
        val original = gate.capture()
        checkNotNull(gate.fail(original))
        assertFalse(gate.isCurrent(gate.capture()))

        val fresh = OrderedMouseSink(pointer.captureSession(), gate::advanceForNavigation,
            enqueue = { release, command -> keyboard.launchInput(release = release) { command() } },
            isAccepted = gate.captureNavigationPermit())
        assertTrue(fresh.isCurrent())
        fresh.update(12, -8, false, false, 0)
        fresh.click(true)
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertTrue(destination.reports.isNotEmpty())
        assertFalse("Touchpad usage must not bypass IME reopen requirement", gate.isCurrent(gate.capture()))
    }

    @Test fun releaseAndClickAwaitReleaseBeforeSubsequentQueuedWork() = runBlocking {
        val events = mutableListOf<String>()
        val delegate = object : MouseSink {
            override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
                events += if (left) "down" else "up"
            }
            override fun click(left: Boolean) { events += "click" }
            override suspend fun awaitIdle() { events += "idle" }
            override suspend fun awaitRelease() { events += "release" }
        }
        val queue = mutableListOf<suspend () -> Unit>()
        val ordered = OrderedMouseSink(delegate, { events += "reset" }, { _, cmd -> queue += cmd })
        ordered.update(0, 0, true, false, 0)
        ordered.update(5, 0, true, false, 0)
        ordered.update(0, 0, false, false, 0)
        ordered.click(true)
        queue.forEach { it() }
        assertEquals(listOf("reset", "reset", "down", "idle", "down", "idle", "up", "release", "click", "release"), events)
    }

    @Test fun rapidOrderedMovesAndFineScrollsCoalesceWithoutOverloadingQueue() = runBlocking {
        val gate = InputSessionGate()
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        keyboard.setInputAdmission(gate::captureNavigationPermit)
        var totalDx = 0
        var totalDy = 0
        var totalFineV = 0
        var totalFineH = 0
        val events = Collections.synchronizedList(mutableListOf<String>())
        val delegate = object : MouseSink {
            override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
                totalDx += dx
                totalDy += dy
                events += if (left) "move:$dx,$dy" else "up"
            }
            override fun scrollFine(vDelta: Int, hDelta: Int) {
                totalFineV += vDelta
                totalFineH += hDelta
                events += "scroll:$vDelta,$hDelta"
            }
            override fun click(left: Boolean) {}
        }
        val receipt = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        keyboard.launchInput { started.complete(Unit); receipt.await() }
        started.await()

        val ordered = OrderedMouseSink(delegate, gate::advanceForNavigation,
            enqueue = { release, command -> keyboard.launchInput(release = release) { command() } },
            isAccepted = gate.captureNavigationPermit())
        ordered.update(0, 0, true, false, 0)
        repeat(100) {
            ordered.update(1, 2, true, false, 0)
            ordered.scrollFine(30, -15)
        }
        ordered.update(0, 0, false, false, 0)
        var tailRan = false
        keyboard.launchInput { tailRan = true }
        receipt.complete(Unit)
        withTimeout(2_000) { keyboard.awaitInputIdle() }

        assertTrue("Queue overloaded instead of coalescing", tailRan)
        assertEquals(100, totalDx)
        assertEquals(200, totalDy)
        assertEquals(3000, totalFineV)
        assertEquals(-1500, totalFineH)
        assertEquals("up", events.last())
    }

    @Test fun midDragRouteSwitchAndResetStillReleaseSppMouseAndKeepSessionUsable() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val destination = Destination()
            val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
            val hidMouse = HidMouseSender(this, destination)
            val sppPackets = Collections.synchronizedList(mutableListOf<ByteArray>())
            val sessionId = SppSessionId("A", 1)
            val sppMouse = SppMouseSink(scope, { sessionId }) { _, bytes ->
                sppPackets += bytes.copyOf()
                true
            }
            var route = InputRoutes.Pointer.SPP_MOUSE
            val router = RoutingMouseSink(
                hidMouse = hidMouse,
                sppMouse = sppMouse,
                order = { sink ->
                    OrderedMouseSink(
                        delegate = sink,
                        onNavigation = {},
                        enqueue = { release, command -> keyboard.launchInput(release = release) { command() } },
                    )
                },
                route = { route },
            )

            fun buttonFlags(): List<Int> = sppPackets.flatMap { bytes ->
                val buffer = ByteBuffer.wrap(bytes)
                buffer.int
                List(buffer.get().toInt() and 255) {
                    buffer.get()
                    val state = buffer.get().toInt()
                    val x = buffer.short.toInt()
                    buffer.short
                    buffer.get()
                    state to x
                }
            }.filter { it.first == 5 }.map { it.second }

            val drag = router.captureSession()
            drag.update(0, 0, true, false, 0)
            withTimeout(2_000) { keyboard.awaitInputIdle() }
            route = InputRoutes.Pointer.HID_MOUSE
            drag.update(0, 0, false, false, 0)
            withTimeout(2_000) { keyboard.awaitInputIdle() }
            assertEquals(listOf(1, 0), buttonFlags())

            route = InputRoutes.Pointer.SPP_MOUSE
            val afterRouteSwitch = router.captureSession()
            afterRouteSwitch.click(true)
            withTimeout(2_000) { keyboard.awaitInputIdle() }
            assertEquals(listOf(1, 0, 1, 0), buttonFlags())

            val pausedDrag = router.captureSession()
            pausedDrag.update(0, 0, true, false, 0)
            withTimeout(2_000) { keyboard.awaitInputIdle() }
            pausedDrag.releaseSession()
            router.reset()
            keyboard.resetImmediately()
            sppMouse.resetImmediately()
            assertEquals(listOf(1, 0, 1, 0, 1, 0), buttonFlags())

            router.captureSession().click(true)
            withTimeout(2_000) { keyboard.awaitInputIdle() }
            assertEquals(listOf(1, 0, 1, 0, 1, 0, 1, 0), buttonFlags())
        } finally {
            scope.cancel()
        }
    }

    @Test fun fullKeyboardQueueStillReleasesDelegateAndSkipsQueuedDown() = runBlocking {
        val destination = Destination()
        val keyboard = HidKeyboardSender(this, destination, { InputMode.SPP }, { true })
        val events = Collections.synchronizedList(mutableListOf<String>())
        val delegate = object : MouseSink {
            override fun update(dx: Int, dy: Int, left: Boolean, right: Boolean, wheel: Int, hWheel: Int) {
                events += if (left) "down" else "up"
            }
            override fun click(left: Boolean) { events += "click" }
            override fun releaseSession() { events += "releaseSession" }
        }
        val ordered = OrderedMouseSink(
            delegate = delegate,
            onNavigation = {},
            enqueue = { release, onRejected, command ->
                keyboard.launchInput(release = release, onRejected = onRejected) { command() }
            },
        )
        HidScope.KeyboardMutex.lock()
        try {
            repeat(HidInputSession.MAX_PENDING_COMMANDS - 1) {
                keyboard.launchInput { HidScope.KeyboardMutex.lock(); HidScope.KeyboardMutex.unlock() }
            }
            // Queue slot 64 holds the DOWN so the subsequent UP hits queue-full rejection.
            ordered.update(0, 0, true, false, 0)
            ordered.update(0, 0, false, false, 0)
        } finally {
            HidScope.KeyboardMutex.unlock()
        }
        withTimeout(2_000) { keyboard.awaitInputIdle() }
        assertEquals(listOf("releaseSession"), events)
    }
}
