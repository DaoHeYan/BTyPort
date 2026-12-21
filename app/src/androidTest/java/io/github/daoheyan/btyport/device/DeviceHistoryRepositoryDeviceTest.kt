package io.github.daoheyan.btyport.device

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Uses isolated preferences: paired devices and the user's BT_RECORDS are never edited. */
@RunWith(AndroidJUnit4::class)
class DeviceHistoryRepositoryDeviceTest {
    private lateinit var prefs: SharedPreferences
    private lateinit var repository: DeviceHistoryRepository

    @Before fun setUp() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        prefs = target.getSharedPreferences("DEVICE_HISTORY_TEST_ONLY", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().commit())
        val isolated = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
        repository = DeviceHistoryRepository(isolated)
    }

    @After fun tearDown() { assertTrue(prefs.edit().clear().commit()) }

    @Test fun orderedMigrationRetiresLegacyKeysAndPreservesDeviceSettings() {
        prefs.edit()
            .putString(V2, JSONArray(listOf("new\nA", "second\nB", "old\nA")).toString())
            .putStringSet(LEGACY, setOf("stale (C)"))
            .putString("LAST_MAC", "B")
            .putStringSet("SPP_DISABLED", setOf("A"))
            .putStringSet("PTP_ENABLED", setOf("B"))
            .commit()
        assertEquals(listOf(SavedDevice("new", "A"), SavedDevice("second", "B")), repository.list())
        assertCurrentBackup()
        assertFalse(prefs.contains(V2))
        assertFalse(prefs.contains(LEGACY))
        assertEquals("B", repository.lastConnectedMac)
        assertFalse(repository.isSppEnabled("A"))
        assertTrue(repository.isPtpEnabled("B"))
    }

    @Test fun originalStringSetMigrationKeepsLastConnectedDeviceFirst() {
        prefs.edit().putStringSet(LEGACY, setOf("alpha (A)", "zeta\nB"))
            .putString("LAST_MAC", "B").commit()
        assertEquals(listOf(SavedDevice("zeta", "B"), SavedDevice("alpha", "A")), repository.list())
        assertCurrentBackup()
        assertFalse(prefs.contains(LEGACY))
    }

    @Test fun existingV3CreatesBackupAndRetiresStaleLegacyData() {
        prefs.edit().putString(V3, encoded(SavedDevice("current", "A")))
            .putString(V2, JSONArray(listOf("stale\nB")).toString()).commit()
        assertEquals(listOf(SavedDevice("current", "A")), repository.list())
        assertCurrentBackup()
        assertFalse(prefs.contains(V2))
    }

    @Test fun corruptPrimaryRestoresTheLatestRenameIncludingSpecialCharacters() {
        repository.save("original", "A")
        repository.rename("A", "新名稱\n(\"桌面\")")
        prefs.edit().putString(V3, "broken").commit()
        assertEquals(listOf(SavedDevice("新名稱\n(\"桌面\")", "A")), repository.list())
        assertCurrentBackup()
    }

    @Test fun recoveryCannotResurrectADeletedDeviceOrItsSettings() {
        repository.save("deleted", "A")
        repository.save("kept", "B")
        repository.lastConnectedMac = "A"
        repository.setSppEnabled("A", false)
        repository.setPtpEnabled("A", true)
        repository.delete("A")
        prefs.edit().putString(V3, "broken")
            .putStringSet(LEGACY, setOf("deleted (A)")).commit()
        assertEquals(listOf(SavedDevice("kept", "B")), repository.list())
        assertNull(repository.lastConnectedMac)
        assertTrue(repository.isSppEnabled("A"))
        assertFalse(repository.isPtpEnabled("A"))
        assertFalse(prefs.contains(LEGACY))
        assertCurrentBackup()
    }

    @Test fun missingPrimaryRestoresAnEmptyLatestBackup() {
        repository.save("deleted", "A")
        repository.delete("A")
        prefs.edit().remove(V3).commit()
        assertEquals(emptyList<SavedDevice>(), repository.list())
        assertEquals("[]", prefs.getString(V3, null))
        assertCurrentBackup()
    }

    @Test fun unreadableCurrentDataDoesNotRestartLegacyMigrationOrOverwriteEvidence() {
        prefs.edit().putString(V3, "broken primary").putString(BACKUP, "broken backup")
            .putString(V2, JSONArray(listOf("old\nA")).toString()).commit()
        repeat(2) { assertEquals(emptyList<SavedDevice>(), repository.list()) }
        assertEquals("broken primary", prefs.getString(V3, null))
        assertEquals("broken backup", prefs.getString(BACKUP, null))
        // An explicit new save is authoritative and can recover the repository.
        repository.save("new", "B")
        assertEquals(listOf(SavedDevice("new", "B")), repository.list())
        assertFalse(prefs.contains(V2))
        assertCurrentBackup()
    }

    @Test fun deleteCommitsHistoryAndDevicePreferencesInSingleEdit() {
        val editCount = AtomicInteger(0)
        val countingPrefs = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                editCount.incrementAndGet()
                return prefs.edit()
            }
        }
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val countingRepo = DeviceHistoryRepository(object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = countingPrefs
        })
        countingRepo.save("PC-1", "AA:BB:CC:DD:EE:01")
        countingRepo.lastConnectedMac = "AA:BB:CC:DD:EE:01"
        countingRepo.setPtpEnabled("AA:BB:CC:DD:EE:01", true)
        countingRepo.setSppEnabled("AA:BB:CC:DD:EE:01", false)

        val before = editCount.get()
        countingRepo.delete("AA:BB:CC:DD:EE:01")

        assertEquals("delete must perform a single SharedPreferences edit", 1, editCount.get() - before)
        assertTrue(countingRepo.list().isEmpty())
        assertNull(countingRepo.lastConnectedMac)
        assertTrue(countingRepo.isSppEnabled("AA:BB:CC:DD:EE:01"))
        assertFalse(countingRepo.isPtpEnabled("AA:BB:CC:DD:EE:01"))
    }

    @Test fun concurrentSavesAcrossInstancesDoNotLoseRecords() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
        val count = 40
        val start = CountDownLatch(1)
        val done = CountDownLatch(count)
        val executor = Executors.newFixedThreadPool(8)
        try {
            repeat(count) { i ->
                val instance = DeviceHistoryRepository(isolated)
                executor.submit {
                    try {
                        start.await(2, TimeUnit.SECONDS)
                        instance.save("Host-$i", "AA:BB:CC:DD:EE:%02X".format(i))
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        val saved = DeviceHistoryRepository(isolated).list().map { it.address }.toSet()
        assertEquals((0 until count).map { "AA:BB:CC:DD:EE:%02X".format(it) }.toSet(), saved)
    }

    private fun assertCurrentBackup() {
        assertNotNull(prefs.getString(V3, null))
        assertEquals(prefs.getString(V3, null), prefs.getString(BACKUP, null))
    }

    private fun encoded(vararg records: SavedDevice): String = JSONArray().apply {
        records.forEach { put(JSONObject().put("name", it.name).put("address", it.address)) }
    }.toString()

    private companion object {
        const val V3 = "HISTORY_ORDERED_V3"
        const val BACKUP = "HISTORY_ORDERED_V3_BACKUP"
        const val V2 = "HISTORY_ORDERED_V2"
        const val LEGACY = "HISTORY"
    }
}
