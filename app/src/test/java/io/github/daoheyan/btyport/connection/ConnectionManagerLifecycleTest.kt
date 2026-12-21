package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import io.github.daoheyan.btyport.state.ConnectionState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConnectionManagerLifecycleTest {

    /** ConnectionState is projected from hardware truth: connect the host the test talks about. */
    private fun connectHardware(address: String?) {
        BluetoothController.setLinkStateForTest(host = address?.let { BluetoothDevice(it) })
    }

    @Before
    fun setUp() {
        connectHardware(null)
        ConnectionManager.resetState()
        ConnectionManager.resetHostPolicyForTest()
    }

    @After
    fun tearDown() {
        connectHardware(null)
        ConnectionManager.resetHostPolicyForTest()
        ConnectionManager.resetState()
    }

    @Test
    fun hidConnectedAppliesCustomNameSavesHistoryAndStartsAutoSpp() {
        val store = FakeHostStore(customNames = mapOf("AA:BB" to "Desk"), sppEnabled = true)
        val autoSppTargets = mutableListOf<String>()
        ConnectionManager.configureHostPolicyForTest(
            store = store,
            autoSpp = { autoSppTargets += it.address },
        )

        connectHardware("AA:BB")
        ConnectionManager.onHidConnected(BluetoothDevice("AA:BB"), "RawHost")

        val state = ConnectionManager.state.value as ConnectionState.Connected
        assertEquals("AA:BB", state.address)
        assertEquals("Desk", state.name)
        assertEquals("Desk", state.displayName)
        assertEquals(listOf("Desk" to "AA:BB"), store.saved)
        assertEquals(listOf("AA:BB"), autoSppTargets)
    }

    @Test
    fun hidConnectedSkipsAutoSppWhenDisabledForHost() {
        val store = FakeHostStore(customNames = mapOf("CC:DD" to "TV Box"), sppEnabled = false)
        val autoSppTargets = mutableListOf<String>()
        ConnectionManager.configureHostPolicyForTest(
            store = store,
            autoSpp = { autoSppTargets += it.address },
        )

        connectHardware("CC:DD")
        ConnectionManager.onHidConnected(BluetoothDevice("CC:DD"), null)

        val state = ConnectionManager.state.value as ConnectionState.Connected
        assertEquals("TV Box", state.displayName)
        assertEquals(listOf("TV Box" to "CC:DD"), store.saved)
        assertTrue(autoSppTargets.isEmpty())
    }

    @Test
    fun connectionProblemStopsSppBeforePublishingFailed() {
        var stateDuringStopSpp: ConnectionState? = null
        var stopCalls = 0
        connectHardware("AA:BB")
        ConnectionManager.onHidConnected(BluetoothDevice("AA:BB"), "Desk")
        ConnectionManager.configureHostPolicyForTest(
            store = null,
            stopSpp = {
                stopCalls++
                stateDuringStopSpp = ConnectionManager.state.value
            },
        )

        ConnectionManager.onConnectionProblem("watchdog timeout")

        assertEquals(1, stopCalls)
        assertTrue(stateDuringStopSpp is ConnectionState.Connected)
        assertEquals(
            ConnectionState.Failed("AA:BB", "watchdog timeout"),
            ConnectionManager.state.value,
        )
    }

    @Test
    fun connectedDisplayNameFallsBackToAddressWhenBlankOrNull() {
        assertEquals("AA:BB", ConnectionState.Connected("AA:BB", null, false).displayName)
        assertEquals("AA:BB", ConnectionState.Connected("AA:BB", "   ", false).displayName)
        assertEquals("Desk", ConnectionState.Connected("AA:BB", "Desk", false).displayName)
    }

    @Test
    fun aclConnectedForActiveHostTriggersAutoSppOnlyWhenHostEnabled() {
        val autoSppTargets = mutableListOf<String>()
        ConnectionManager.configureHostPolicyForTest(
            store = FakeHostStore(customNames = emptyMap(), sppEnabled = true),
            autoSpp = { autoSppTargets += it.address },
        )
        ConnectionManager.onAclConnectedForActiveHost(BluetoothDevice("AA:BB"))
        assertEquals(listOf("AA:BB"), autoSppTargets)

        ConnectionManager.configureHostPolicyForTest(
            store = FakeHostStore(customNames = emptyMap(), sppEnabled = false),
            autoSpp = { autoSppTargets += it.address },
        )
        ConnectionManager.onAclConnectedForActiveHost(BluetoothDevice("CC:DD"))
        assertEquals(listOf("AA:BB"), autoSppTargets)
    }

    @Test
    fun stateCollectorRunsOutsideStateLockAndSeesReentrantUpdates() = runBlocking {
        val observed = mutableListOf<ConnectionState>()
        var triggeredReentrant = false
        val job = launch(
            start = CoroutineStart.UNDISPATCHED,
            context = Dispatchers.Unconfined,
        ) {
            ConnectionManager.state.collect { state ->
                observed += state
                var acquired = false
                val probe = Thread {
                    ConnectionManager.forgetDisplayName("NO:NE")
                    acquired = true
                }.apply { isDaemon = true; start() }
                probe.join(2_000)
                assertTrue("stateLock must not be held while notifying state collectors ($state)", acquired)
                if (state is ConnectionState.Connected && !triggeredReentrant) {
                    triggeredReentrant = true
                    ConnectionManager.onConnectionProblem("reentrant failure")
                }
            }
        }
        try {
            connectHardware("AA:BB")
            ConnectionManager.onHidConnected(BluetoothDevice("AA:BB"), "Desk")
            assertEquals(
                ConnectionState.Failed("AA:BB", "reentrant failure"),
                ConnectionManager.state.value,
            )
            assertTrue(observed.any { it is ConnectionState.Connected })
            assertTrue(observed.last() is ConnectionState.Failed)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun transitionAbortedClearsPreparingConnectingAndDisconnecting() {
        ConnectionManager.dispatchForTest(io.github.daoheyan.btyport.state.ConnectionEvent.ConnectRequested("AA:BB", hardwareReady = false))
        assertTrue(ConnectionManager.state.value is ConnectionState.Preparing)
        ConnectionManager.dispatchForTest(io.github.daoheyan.btyport.state.ConnectionEvent.TransitionAborted)
        assertEquals(ConnectionState.Idle, ConnectionManager.state.value)

        ConnectionManager.dispatchForTest(io.github.daoheyan.btyport.state.ConnectionEvent.ConnectRequested("AA:BB", hardwareReady = true))
        assertTrue(ConnectionManager.state.value is ConnectionState.Connecting)
        ConnectionManager.dispatchForTest(io.github.daoheyan.btyport.state.ConnectionEvent.TransitionAborted)
        assertEquals(ConnectionState.Idle, ConnectionManager.state.value)

        ConnectionManager.dispatchForTest(io.github.daoheyan.btyport.state.ConnectionEvent.DisconnectRequested("AA:BB", nextTargetAddress = "CC:DD"))
        assertTrue(ConnectionManager.state.value is ConnectionState.Disconnecting)
        ConnectionManager.dispatchForTest(io.github.daoheyan.btyport.state.ConnectionEvent.TransitionAborted)
        assertEquals(ConnectionState.Idle, ConnectionManager.state.value)
    }

    private class FakeHostStore(
        private val customNames: Map<String, String>,
        private val sppEnabled: Boolean,
    ) : ConnectionManager.HostStore {
        val saved = mutableListOf<Pair<String, String>>()

        override fun customName(address: String, defaultName: String?): String =
            customNames[address] ?: defaultName?.takeIf { it.isNotBlank() } ?: address

        override fun save(name: String, address: String) {
            saved += name to address
        }

        override fun isSppEnabled(address: String): Boolean = sppEnabled
    }
}
