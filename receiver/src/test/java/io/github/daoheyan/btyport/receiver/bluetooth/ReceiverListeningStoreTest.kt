package io.github.daoheyan.btyport.receiver.bluetooth

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverListeningStoreTest {
    @Test
    fun firstConfigurationAllowsAutomaticStartWithoutAlreadyRequestingAService() {
        val store = ReceiverListeningStore(memoryPreferences())
        assertFalse(store.requested)
        assertTrue(store.automaticStartAllowed)
    }

    @Test
    fun explicitStopSurvivesStoreRecreationAndRepeatedAutomaticChecks() {
        val preferences = memoryPreferences()
        val store = ReceiverListeningStore(preferences)
        store.requested = true
        store.requested = false

        repeat(3) {
            val recreated = ReceiverListeningStore(preferences)
            assertFalse(recreated.automaticStartAllowed)
            assertFalse(recreated.requested)
        }
    }

    @Test
    fun explicitStartAllowsSubsequentAutomaticRecovery() {
        val preferences = memoryPreferences()
        val store = ReceiverListeningStore(preferences)
        store.requested = false
        store.requested = true

        val recreated = ReceiverListeningStore(preferences)
        assertTrue(recreated.requested)
        assertTrue(recreated.automaticStartAllowed)
    }

    private fun memoryPreferences(): SharedPreferences {
        val saved = mutableMapOf<String, Boolean>()
        val pending = mutableMapOf<String, Boolean>()
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putBoolean" -> { pending[args!![0] as String] = args[1] as Boolean; proxy }
                "commit" -> { saved.putAll(pending); pending.clear(); true }
                else -> error("Unexpected editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "contains" -> saved.containsKey(args!![0] as String)
                "getBoolean" -> saved[args!![0] as String] ?: args[1]
                "edit" -> editor
                else -> error("Unexpected preferences call: ${method.name}")
            }
        } as SharedPreferences
    }
}
