package io.github.daoheyan.btyport.receiver.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiverTimingPolicyTest {
    @Test
    fun `HELLO expires at five seconds but not one millisecond before`() {
        assertNull(expired(nowMs = 4_999))
        assertEquals(
            ReceiverTimingPolicy.ExpiredDeadline.HELLO,
            expired(nowMs = 5_000),
        )
    }

    @Test
    fun `write deadline takes priority and expires at two seconds`() {
        assertNull(expired(nowMs = 11_999, establishedAtMs = 1_000, writeStartedAtMs = 10_000))
        assertEquals(
            ReceiverTimingPolicy.ExpiredDeadline.WRITE,
            expired(nowMs = 12_000, establishedAtMs = 1_000, writeStartedAtMs = 10_000),
        )
    }

    @Test
    fun `established session expires only after sixteen seconds idle`() {
        assertNull(
            expired(
                nowMs = 17_000,
                establishedAtMs = 1_000,
                lastFrameAtMs = 1_000,
            ),
        )
        assertEquals(
            ReceiverTimingPolicy.ExpiredDeadline.ESTABLISHED_IDLE,
            expired(
                nowMs = 17_001,
                establishedAtMs = 1_000,
                lastFrameAtMs = 1_000,
            ),
        )
    }

    @Test
    fun `recent established frame refreshes idle deadline`() {
        assertNull(
            expired(
                nowMs = 20_000,
                establishedAtMs = 1_000,
                lastFrameAtMs = 19_000,
            ),
        )
    }

    private fun expired(
        nowMs: Long,
        establishedAtMs: Long? = null,
        lastFrameAtMs: Long? = establishedAtMs,
        writeStartedAtMs: Long? = null,
    ): ReceiverTimingPolicy.ExpiredDeadline? = ReceiverTimingPolicy.expiredDeadline(
        nowMs = nowMs,
        acceptedAtMs = 0,
        establishedAtMs = establishedAtMs,
        lastEstablishedFrameAtMs = lastFrameAtMs,
        writeStartedAtMs = writeStartedAtMs,
    )
}
