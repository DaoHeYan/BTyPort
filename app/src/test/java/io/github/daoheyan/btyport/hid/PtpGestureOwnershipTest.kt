package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.reports.PtpContact
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class PtpGestureOwnershipTest {
    private class Destination : HidReportSink {
        var epoch = 1
        val frames = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        override fun send(reportId: Int, data: ByteArray): Boolean = error("Capture first")
        override fun captureSession(): HidReportSink {
            val owner = epoch
            return object : HidReportSink {
                override fun isCurrent() = epoch == owner
                override fun send(reportId: Int, data: ByteArray): Boolean {
                    if (!isCurrent()) return false
                    frames += owner to data.copyOf()
                    return true
                }
            }
        }
    }

    private suspend fun CoroutineScope.drain() {
        val commands = coroutineContext[Job]!!.children.toList()
        withTimeout(2000) { commands.joinAll() }
    }

    @Test fun oldPtpMoveAndUpCannotCaptureReplacementEvenAfterTheBatchDrains() = runBlocking {
        val destination = Destination()
        val sender = HidTouchpadSender(this, destination)
        val gesture = sender.captureSession()
        gesture.frame(listOf(PtpContact(1, 1, 1, true)), false)
        drain()
        assertEquals(1, destination.frames.size)
        destination.epoch++
        assertFalse(gesture.isCurrent())
        gesture.frame(listOf(PtpContact(1, 20, 20, true)), false)
        gesture.releaseSession()
        drain()
        assertEquals(1, destination.frames.size)
        sender.captureSession().frame(listOf(PtpContact(2, 50, 50, true)), false)
        drain()
        assertEquals(listOf(1, 2), destination.frames.map { it.first })
    }

    @Test fun aRouteChangeWithSameHidCanStillReleaseOnlyItsCapturedContacts() = runBlocking {
        val destination = Destination()
        val sender = HidTouchpadSender(this, destination)
        val gesture = sender.captureSession()
        gesture.frame(listOf(PtpContact(1, 1, 1, true)), false)
        drain()
        gesture.releaseSession()
        drain()
        assertTrue(destination.frames.last().second.all { it == 0.toByte() })
        assertTrue(destination.frames.all { it.first == 1 })
    }
}
