package io.github.daoheyan.btyport.spp

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import io.github.daoheyan.btyport.state.SppSessionId

class SppMouseSinkTest {
    @Test fun capturedGestureClickAndCleanupUseOriginalSession() = runBlocking {
        val peer = Peer()
        val mouse = peer.mouse(this).captureSession()
        assertTrue(mouse.isCurrent())
        mouse.click(true)
        assertEquals(listOf(1, 0), peer.packets.flatMap { contacts(it.second) }.map { it.x })
        mouse.update(0, 0, true, false, 0)
        mouse.releaseSession()
        assertEquals(listOf(1, 0, 1, 0), peer.packets.flatMap { contacts(it.second) }.map { it.x })
        peer.current = SppSessionId("A", 2)
        assertFalse(mouse.isCurrent())
        mouse.click(true); mouse.releaseSession()
        assertEquals(4, peer.packets.size)
    }

    @Test fun replacementCapturedSessionClearsUnreleasedDragStateFromPriorSession() = runBlocking {
        val peer = Peer()
        val root = peer.mouse(this)
        val first = root.captureSession()
        first.update(0, 0, true, false, 0)
        peer.current = SppSessionId("A", 2)
        val second = root.captureSession()
        second.update(15, -5, false, false, 0)
        second.update(0, 0, false, true, 0)
        second.update(0, 0, false, false, 0)
        val secondPackets = peer.packets.filter { it.first == SppSessionId("A", 2) }
        val buttonEvents = secondPackets.flatMap { contacts(it.second) }.filter { it.state == 5 }
        assertEquals(listOf(2, 0), buttonEvents.map { it.x })
    }
    @Test fun anotherGestureCannotReleaseAHeldButtonOrEndAPinch() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val peer = Peer()
            val root = peer.mouse(scope)
            val drag = root.captureSession()
            val other = root.captureSession()
            fun all() = peer.packets.flatMap { contacts(it.second) }
            fun buttons() = all().filter { it.state == 5 }.map { it.x }

            drag.update(0, 0, true, false, 0)
            other.update(7, 0, false, false, 0)
            other.click(true)
            other.update(0, 0, false, true, 0)
            other.releaseSession()
            assertEquals("another gesture changed the held button", listOf(1), buttons())
            assertTrue("another gesture lost its movement", all().any { it.state == 4 && it.x == 7 })

            drag.update(0, 0, false, false, 0)
            assertEquals(listOf(1, 0), buttons())
            other.click(false)
            assertEquals("a freed button was not usable again", listOf(1, 0, 2, 0), buttons())

            drag.pinchBegin(1, 1, 2, 2)
            other.pinchUpdate(3, 3, 4, 4); other.pinchEnd(); other.releaseSession()
            assertEquals("another gesture touched the pinch", 0, all().count { it.state == 9 || it.state == 10 })
            drag.releaseSession()
            assertEquals(1, all().count { it.state == 10 })
        } finally { scope.cancel() }
    }

    private class Peer {
        var current: SppSessionId? = SppSessionId("A", 1)
        val packets = mutableListOf<Pair<SppSessionId, ByteArray>>()
        var afterSend: () -> Unit = {}
        fun mouse(scope: CoroutineScope) = SppMouseSink(scope, { current }) { owner, bytes ->
            if (owner != current) false else {
                packets += owner to bytes.copyOf()
                afterSend()
                true
            }
        }
    }

    private suspend fun awaitFlush(scope: CoroutineScope) {
        withTimeout(2_000) { scope.coroutineContext[Job]!!.children.toList().joinAll() }
    }
    private data class Contact(val state: Int, val x: Int, val y: Int, val wheel: Int)
    private fun contacts(bytes: ByteArray): List<Contact> {
        val buffer = ByteBuffer.wrap(bytes)
        buffer.int
        return List(buffer.get().toInt() and 255) {
            buffer.get()
            Contact(buffer.get().toInt(), buffer.short.toInt(), buffer.short.toInt(), buffer.get().toInt())
        }
    }

    @Test fun buttonReleaseFlushesPendingDragFirst() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val received = mutableListOf<Contact>()
            val mouse = SppMouseSink(scope, { SppSessionId("A", 1) }) { _, bytes ->
                received += contacts(bytes); true
            }
            mouse.update(10, 0, true, false, 0, 0)
            mouse.update(20, 0, true, false, 0, 0)
            mouse.update(0, 0, false, false, 0, 0)
            assertEquals(listOf(5, 4, 4, 5), received.map { it.state })
            assertEquals(listOf(1, 10, 20, 0), received.map { it.x })
        } finally { scope.cancel() }
    }

    @Test fun oversizedDeltasAreSplitWithoutClipping() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val received = mutableListOf<Contact>()
            val mouse = SppMouseSink(scope, { SppSessionId("A", 1) }) { _, bytes ->
                received += contacts(bytes); true
            }
            mouse.update(100000, -100000, false, false, 1000, -100000)
            val moves = received.filter { it.state == 4 }
            assertEquals(100000, moves.sumOf { it.x })
            assertEquals(-100000, moves.sumOf { it.y })
            assertEquals(1000, moves.sumOf { it.wheel })
            assertEquals(-100000, received.filter { it.state == 6 }.sumOf { it.x })
        } finally { scope.cancel() }
    }

    @Test fun scrollFineEncodesStateSevenWithVerticalAndHorizontalDeltas() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val received = mutableListOf<Contact>()
            val mouse = SppMouseSink(scope, { SppSessionId("A", 1) }) { _, bytes ->
                received += contacts(bytes); true
            }
            mouse.scrollFine(vDelta = 30, hDelta = -15)
            val fine = received.filter { it.state == 7 }
            assertEquals(1, fine.size)
            assertEquals(-15, fine.single().x)
            assertEquals(30, fine.single().y)
        } finally { scope.cancel() }
    }

    @Test fun scrollFineFallsBackToNotchedWheelForPeersWithoutFineScrollCapability() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            var session = SppSessionId("A", 1)
            val sent = mutableListOf<Pair<SppSessionId, List<Contact>>>()
            val mouse = SppMouseSink(
                scope = scope,
                captureDestination = { session },
                sendPacket = { owner, bytes -> sent += owner to contacts(bytes); true },
                supportsFineScroll = { false },
            )
            // Sub-notch increments accumulate without emitting state 7.
            mouse.scrollFine(vDelta = 40, hDelta = -60)
            mouse.scrollFine(vDelta = 40, hDelta = 0)
            assertTrue(sent.isEmpty())

            // Reaching 120 emits a single state 4 vertical notch and state 6 horizontal notch.
            mouse.scrollFine(vDelta = 40, hDelta = -60)
            mouse.scrollFine(vDelta = 50, hDelta = 0)
            awaitFlush(scope)
            val all = sent.flatMap { it.second }
            assertTrue(all.none { it.state == 7 })
            assertEquals(listOf(1), all.filter { it.state == 4 }.map { it.wheel })
            assertEquals(listOf(-1), all.filter { it.state == 6 }.map { it.x })

            // Replacing the session resets un-emitted sub-notch remainder.
            session = SppSessionId("A", 2)
            sent.clear()
            mouse.scrollFine(vDelta = 70, hDelta = 0)
            awaitFlush(scope)
            assertTrue("Leftover 50 units from old session must not carry into new session", sent.isEmpty())
            mouse.scrollFine(vDelta = 50, hDelta = 0)
            awaitFlush(scope)
            assertEquals(listOf(1), sent.flatMap { it.second }.filter { it.state == 4 }.map { it.wheel })
        } finally { scope.cancel() }
    }

    @Test fun pendingMovementAndWheelsCannotAdoptReplacementHostOrSameAddressSession() = runBlocking {
        for (replacement in listOf(SppSessionId("B", 2), SppSessionId("A", 2))) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val peer = Peer()
                val mouse = peer.mouse(scope)
                mouse.update(10, 0, false, false, 0)
                mouse.update(20, -30, false, false, 2, 3)
                peer.current = replacement
                awaitFlush(scope)
                assertEquals(1, peer.packets.size)
                assertEquals(SppSessionId("A", 1), peer.packets.single().first)
                mouse.update(40, 50, false, false, 4, 5)
                awaitFlush(scope)
                assertEquals(replacement, peer.packets.last().first)
                assertEquals(listOf(Contact(4, 40, 50, 4), Contact(6, 5, 0, 0)),
                    contacts(peer.packets.last().second))
            } finally { scope.cancel() }
        }
    }

    @Test fun freshMovementDoesNotMergeWithAnOldPendingBatch() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val peer = Peer()
            val mouse = peer.mouse(scope)
            mouse.update(10, 0, false, false, 0)
            mouse.update(20, 0, false, false, 0)
            peer.current = SppSessionId("B", 2)
            mouse.update(30, 0, false, false, 0)
            awaitFlush(scope)
            assertEquals(listOf("A", "B"), peer.packets.map { it.first.address })
            assertEquals(listOf(10, 30), peer.packets.map { contacts(it.second).single().x })
        } finally { scope.cancel() }
    }

    @Test fun dragKeepsOwnerThroughPartialReleaseAndClickUntilAllButtonsAreUp() = runBlocking {
        for (replacement in listOf(SppSessionId("B", 2), SppSessionId("A", 2))) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val peer = Peer()
                val mouse = peer.mouse(scope)
                mouse.update(10, 0, true, true, 0)
                peer.current = replacement
                mouse.update(20, 0, false, true, 0)
                mouse.click(true)
                mouse.update(30, 0, false, true, 0)
                mouse.update(0, 0, false, false, 0)
                awaitFlush(scope)
                assertTrue(peer.packets.all { it.first == SppSessionId("A", 1) })
                peer.packets.clear()
                mouse.update(40, 0, true, false, 0)
                mouse.update(0, 0, false, false, 0)
                awaitFlush(scope)
                assertTrue(peer.packets.all { it.first == replacement })
                assertEquals(listOf(5, 4, 5), peer.packets.flatMap { contacts(it.second) }.map { it.state })
                assertEquals(listOf(1, 40, 0), peer.packets.flatMap { contacts(it.second) }.map { it.x })
            } finally { scope.cancel() }
        }
    }

    @Test fun heldGestureWithNoInitialSessionDoesNotStartAfterConnectionAppears() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val peer = Peer().apply { current = null }
            val mouse = peer.mouse(scope)
            mouse.update(10, 0, true, false, 0)
            mouse.pinchBegin(0, 0, 100, 100)
            peer.current = SppSessionId("B", 2)
            mouse.update(20, 0, true, false, 0)
            mouse.click(true)
            mouse.pinchUpdate(1, 1, 99, 99)
            mouse.pinchEnd()
            mouse.update(0, 0, false, false, 0)
            awaitFlush(scope)
            assertTrue(peer.packets.isEmpty())
            mouse.click(true)
            assertEquals(listOf(1, 0), peer.packets.flatMap { contacts(it.second) }.map { it.x })
        } finally { scope.cancel() }
    }

    @Test fun pinchContinuationAndEndStayWithOldOwnerAndFreshPinchWorks() = runBlocking {
        for (replacement in listOf(SppSessionId("B", 2), SppSessionId("A", 2))) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val peer = Peer()
                val mouse = peer.mouse(scope)
                mouse.pinchBegin(0, 0, 100, 100)
                peer.current = replacement
                mouse.pinchUpdate(1, 1, 99, 99)
                mouse.pinchEnd()
                assertEquals(1, peer.packets.size)
                assertEquals(SppSessionId("A", 1), peer.packets.single().first)
                peer.packets.clear()
                mouse.pinchBegin(10, 10, 90, 90)
                mouse.pinchUpdate(20, 20, 80, 80)
                mouse.pinchEnd()
                assertTrue(peer.packets.all { it.first == replacement })
                assertEquals(listOf(8, 8, 9, 9, 10), peer.packets.flatMap { contacts(it.second) }.map { it.state })
            } finally { scope.cancel() }
        }
    }

    @Test fun clickReleaseCannotAdoptSessionReplacedDuringPress() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val peer = Peer()
            val mouse = peer.mouse(scope)
            peer.afterSend = { peer.current = SppSessionId("A", 2) }
            mouse.click(true)
            assertEquals(1, peer.packets.size)
            assertEquals(1, contacts(peer.packets.single().second).single().x)
            peer.afterSend = {}
            mouse.click(true)
            assertEquals(listOf(1L, 2L, 2L), peer.packets.map { it.first.generation })
        } finally { scope.cancel() }
    }

    @Test fun replacementDuringSplitStopsRemainingOldDeltasWithoutReplayingThem() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val peer = Peer()
            val mouse = peer.mouse(scope)
            peer.afterSend = { peer.current = SppSessionId("B", 2) }
            mouse.update(100_000, 0, false, false, 0)
            assertEquals(1, peer.packets.size)
            assertEquals(32767, contacts(peer.packets.single().second).single().x)
            peer.afterSend = {}
            mouse.update(30, 0, false, false, 0)
            awaitFlush(scope)
            assertEquals(listOf(32767, 30), peer.packets.map { contacts(it.second).single().x })
        } finally { scope.cancel() }
    }

    @Test fun resetImmediatelyReleasesHeldButtonsAndPinchWithoutLockingFreshSession() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val peer = Peer()
            val root = peer.mouse(scope)
            val held = root.captureSession()
            held.update(0, 0, true, false, 0)
            held.pinchBegin(10, 10, 90, 90)
            root.resetImmediately()

            val all = peer.packets.flatMap { contacts(it.second) }
            assertEquals(listOf(1, 0), all.filter { it.state == 5 }.map { it.x })
            assertEquals(1, all.count { it.state == 10 })

            peer.packets.clear()
            val fresh = root.captureSession()
            fresh.click(true)
            fresh.pinchBegin(0, 0, 100, 100)
            fresh.pinchEnd()
            val freshAll = peer.packets.flatMap { contacts(it.second) }
            assertEquals(listOf(1, 0), freshAll.filter { it.state == 5 }.map { it.x })
            assertEquals(1, freshAll.count { it.state == 10 })
        } finally { scope.cancel() }
    }
}
