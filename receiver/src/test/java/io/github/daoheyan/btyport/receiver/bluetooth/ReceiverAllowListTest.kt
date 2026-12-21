package io.github.daoheyan.btyport.receiver.bluetooth

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverAllowListTest {
    @Test
    fun freshInstallDeniesUntilExplicitlyGranted() {
        val store = ReceiverAllowList(memoryPreferences())
        assertTrue(store.addresses().isEmpty())
        assertFalse(store.contains(PEER))
        store.replace(setOf(PEER.lowercase()))
        assertTrue(store.contains(PEER))
        assertFalse(store.contains("AA:BB:CC:DD:EE:00"))
    }

    @Test
    fun grantAndRevocationAreVisibleToExistingAndRecreatedReaders() {
        val preferences = memoryPreferences()
        val settings = ReceiverAllowList(preferences)
        val runtime = ReceiverAllowList(preferences)
        settings.replace(setOf(PEER))
        assertTrue(runtime.contains(PEER))
        assertTrue(ReceiverAllowList(preferences).contains(PEER))
        settings.replace(emptySet())
        assertFalse(runtime.contains(PEER))
        assertFalse(ReceiverAllowList(preferences).contains(PEER))
    }

    @Test
    fun callerCannotMutateSavedGrantsWithoutSaving() {
        val store = ReceiverAllowList(memoryPreferences())
        val selected = mutableSetOf(PEER)
        store.replace(selected)
        selected.clear()
        assertEquals(setOf(PEER), store.addresses())
    }

    @Test
    fun replaceCommitsSynchronously() {
        val commits = mutableListOf<String>()
        val store = ReceiverAllowList(memoryPreferences(onPersist = commits::add))
        store.replace(setOf(PEER))
        assertEquals(listOf("commit"), commits)
    }

    /** Only the storage boundary is faked; test the production store and its readers. */
    private fun memoryPreferences(onPersist: (String) -> Unit = {}): SharedPreferences {
        val saved = mutableMapOf<String, Set<String>>()
        val pending = mutableMapOf<String, Set<String>>()
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putStringSet" -> {
                    @Suppress("UNCHECKED_CAST")
                    pending[args!![0] as String] = (args[1] as Set<String>).toSet()
                    proxy
                }
                "commit" -> {
                    onPersist("commit")
                    saved.putAll(pending)
                    pending.clear()
                    true
                }
                "apply" -> {
                    onPersist("apply")
                    saved.putAll(pending)
                    pending.clear()
                    null
                }
                else -> error("Unexpected editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getStringSet" -> saved[args!![0] as String] ?: args[1]
                "edit" -> editor
                else -> error("Unexpected preferences call: ${method.name}")
            }
        } as SharedPreferences
    }

    private companion object {
        const val PEER = "AA:BB:CC:DD:EE:FF"
    }
}
