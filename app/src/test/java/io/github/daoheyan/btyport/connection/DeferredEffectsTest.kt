package io.github.daoheyan.btyport.connection

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DeferredEffectsTest {
    private val effects = DeferredEffects()

    @Test fun emitOutsideGuardedSectionRunsImmediately() {
        val log = mutableListOf<String>()
        effects.emit { log += "a" }
        assertEquals(listOf("a"), log)
    }

    @Test fun guardedEffectsRunAfterOutermostSectionInEmissionOrder() {
        val log = mutableListOf<String>()
        effects.guarded {
            effects.emit { log += "outer-1" }
            effects.guarded {
                effects.emit { log += "inner" }
                log += "inner-body"
            }
            assertEquals("Nested exit must not deliver while the outer section is still held",
                listOf("inner-body"), log)
            effects.emit { log += "outer-2" }
            log += "outer-body"
        }
        assertEquals(listOf("inner-body", "outer-body", "outer-1", "inner", "outer-2"), log)
    }

    @Test fun effectsEmittedWhileDrainingAreAppendedNotReentrant() {
        val log = mutableListOf<String>()
        effects.guarded {
            effects.emit {
                log += "first-start"
                effects.guarded { effects.emit { log += "nested" } }
                effects.emit { log += "appended" }
                log += "first-end"
            }
            effects.emit { log += "second" }
        }
        assertEquals(listOf("first-start", "first-end", "second", "nested", "appended"), log)
    }

    @Test fun failingEffectDoesNotSkipLaterEffectsAndIsRethrown() {
        val log = mutableListOf<String>()
        val failure = IllegalStateException("listener failed")
        try {
            effects.guarded {
                effects.emit { throw failure }
                effects.emit { log += "after" }
            }
            fail("First failure must propagate")
        } catch (e: IllegalStateException) { assertSame(failure, e) }
        assertEquals(listOf("after"), log)
        assertFalse(effects.isDeferring)
    }

    @Test fun guardedFailureKeepsItsOwnExceptionAndStillDeliversEffects() {
        val log = mutableListOf<String>()
        val bodyFailure = IllegalArgumentException("body")
        val effectFailure = IllegalStateException("effect")
        try {
            effects.guarded<Unit> {
                effects.emit { log += "delivered"; throw effectFailure }
                throw bodyFailure
            }
            fail("Body failure must propagate")
        } catch (e: IllegalArgumentException) {
            assertSame(bodyFailure, e)
            assertSame(effectFailure, e.suppressed.single())
        }
        assertEquals(listOf("delivered"), log)
    }

    @Test fun queuesArePerThread() {
        val log = java.util.concurrent.CopyOnWriteArrayList<String>()
        effects.guarded {
            effects.emit { log += "main" }
            val other = thread { effects.emit { log += "other" } }
            other.join(TimeUnit.SECONDS.toMillis(2))
            assertEquals("Another thread outside a guarded section delivers immediately", listOf("other"), log)
        }
        assertEquals(listOf("other", "main"), log)
    }
}
