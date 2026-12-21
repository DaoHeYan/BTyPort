package io.github.daoheyan.btyport.hid

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test

class HidScopeLaneTest {
    @Test fun pointerLaneAdvancesWhileKeyboardLaneIsLocked() = runBlocking {
        HidScope.KeyboardMutex.lock()
        try {
            val pointerRan = CompletableDeferred<Unit>()
            val pointer = async(HidScope.PointerDispatcher) {
                HidScope.PointerMutex.lock()
                try { pointerRan.complete(Unit) } finally { HidScope.PointerMutex.unlock() }
            }

            withTimeout(1_000) { pointerRan.await() }
            assertTrue(pointer.isCompleted)
        } finally {
            HidScope.KeyboardMutex.unlock()
        }
    }
}
