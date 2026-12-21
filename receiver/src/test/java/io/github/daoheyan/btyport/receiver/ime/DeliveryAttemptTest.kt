package io.github.daoheyan.btyport.receiver.ime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeliveryAttemptTest {
    @Test
    fun `cancellation before claim permanently prevents commit`() {
        val attempt = DeliveryAttempt()

        assertTrue(attempt.cancelBeforeCommit())
        assertTrue(attempt.isCancelled)
        assertFalse(attempt.claimCommit())
    }

    @Test
    fun `commit claim prevents timeout from claiming cancellation`() {
        val attempt = DeliveryAttempt()

        assertTrue(attempt.claimCommit())
        assertFalse(attempt.cancelBeforeCommit())
        assertFalse(attempt.isCancelled)
    }
}
