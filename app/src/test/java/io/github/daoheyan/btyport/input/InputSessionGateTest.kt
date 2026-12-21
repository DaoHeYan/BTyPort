package io.github.daoheyan.btyport.input

import org.junit.Assert.*
import org.junit.Test

class InputSessionGateTest {
    @Test fun orderedNavigationRejectsOldCallbacksButPreservesAcceptedDelivery() {
        val gate = InputSessionGate()
        val text = gate.capture()
        val permit = gate.captureNavigationPermit()
        gate.advanceForNavigation()
        assertFalse(gate.isCurrent(text))
        assertTrue(gate.canDeliver(text))
        assertTrue(permit())
        assertTrue(gate.isCurrent(gate.capture()))
        gate.invalidate()
        assertFalse(gate.canDeliver(text))
        assertFalse(permit())
    }

    @Test fun predecessorFailureClosesNavigationAndFreshEditorWithoutRevivingOnReopen() {
        val gate = InputSessionGate()
        val original = gate.capture()
        gate.advanceForNavigation()
        val navigation = gate.captureNavigationPermit()
        val freshEditor = gate.capture()
        val failed = checkNotNull(gate.fail(original))
        assertTrue(gate.isAwaitingReopen(failed))
        assertFalse(navigation())
        assertFalse(gate.canDeliver(freshEditor))
        gate.reopen()
        assertFalse(navigation())
        assertFalse(gate.canDeliver(freshEditor))
        assertTrue(gate.isCurrent(gate.capture()))
    }

    @Test fun navigationRejectsLateImeCallbacksAndAcceptsFreshContext() {
        val gate = InputSessionGate()
        val old = gate.capture()
        gate.invalidate()
        assertFalse(gate.isCurrent(old))
        assertNull(gate.fail(old))
        assertTrue(gate.isCurrent(gate.capture()))
    }

    @Test fun navigationCannotReopenAFailedSession() {
        val gate = InputSessionGate()
        gate.fail(gate.capture())
        gate.invalidate()
        assertFalse(gate.isCurrent(gate.capture()))
        gate.reopen()
        assertTrue(gate.isCurrent(gate.capture()))
    }
    @Test fun failureRejectsOldAndAutomaticallyRecreatedConnectionsUntilReopen() {
        val gate = InputSessionGate()
        val original = gate.capture()
        assertTrue(gate.isCurrent(original))

        val failedGeneration = gate.fail(original)!!
        assertTrue(gate.isAwaitingReopen(failedGeneration))
        assertFalse(gate.isCurrent(original))
        val recreatedByIme = gate.capture()
        assertFalse(gate.isCurrent(recreatedByIme))

        gate.reopen()
        assertFalse(gate.isAwaitingReopen(failedGeneration))
        assertFalse(gate.isCurrent(recreatedByIme))
        assertTrue(gate.isCurrent(gate.capture()))
        assertNull(gate.fail(original))
    }

    @Test fun navigationPermitCancelsQueuedWorkOnFailureButAllowsFreshNavigationWhileAwaitingReopen() {
        val gate = InputSessionGate()
        val text = gate.capture()
        val queuedBeforeFailure = gate.captureNavigationPermit()
        assertTrue(queuedBeforeFailure())
        gate.advanceForNavigation()
        assertTrue(queuedBeforeFailure())

        val failedGeneration = checkNotNull(gate.fail(text))
        assertTrue(gate.isAwaitingReopen(failedGeneration))
        assertFalse("In-flight navigation before fail must be cancelled", queuedBeforeFailure())

        val freshTouchpadGesture = gate.captureNavigationPermit()
        assertTrue("Fresh touchpad/navigation after IME fail must work while awaiting reopen", freshTouchpadGesture())
        gate.reopen()
        assertTrue("Ongoing touchpad gesture survives IME reopen", freshTouchpadGesture())
    }

    @Test fun resetIfCurrentInvalidatesStaleSiblingsAndAdvancesNavigationWithoutAwaitingReopen() {
        val gate = InputSessionGate()
        val active = gate.capture()
        val staleSibling = gate.capture()
        val navBefore = gate.captureNavigationPermit()
        assertTrue(gate.isCurrent(active))
        assertTrue(navBefore())

        assertNull(gate.resetIfCurrent(active - 1))
        val resetGeneration = checkNotNull(gate.resetIfCurrent(active))
        assertTrue(gate.isCurrent(resetGeneration))
        assertFalse(gate.isCurrent(active))
        assertFalse(gate.isCurrent(staleSibling))
        assertFalse(navBefore())
        assertFalse("Soft rejection keeps keyboard ready for fresh capture", gate.isAwaitingReopen(active))

        val fresh = gate.capture()
        assertEquals(resetGeneration, fresh)
        assertTrue(gate.isCurrent(fresh))
        val navAfter = gate.captureNavigationPermit()
        assertTrue(navAfter())

        // A hard failure or invalidation before the UI runnable executes retires resetGeneration.
        assertNotNull(gate.fail(fresh))
        assertTrue(gate.isAwaitingReopen())
        assertFalse(gate.isCurrent(resetGeneration))
        gate.reopen()
        assertFalse(gate.isAwaitingReopen())
    }
}
