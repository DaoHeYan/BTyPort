package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.os.Handler
import io.github.daoheyan.btyport.state.ConnectionEvent
import io.github.daoheyan.btyport.state.ConnectionState
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** ConnectionManager.state follows BluetoothController.hardware through the production event wiring. */
class ConnectionStateProjectionTest {
    private val controller = BluetoothController
    private var previousEvents: Any? = null
    private fun controllerField(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }

    @Before fun start() {
        Handler.reset()
        previousEvents = controllerField("connectionEvents").get(controller)
        val managerEvents = ConnectionManager.javaClass.getDeclaredField("controllerEvents")
            .apply { isAccessible = true }.get(ConnectionManager)
        controllerField("connectionEvents").set(controller, managerEvents)
        controller.setLinkStateForTest(hid = null, host = null, pending = null)
        ConnectionManager.resetHostPolicyForTest()
        ConnectionManager.resetState()
    }

    @After fun stop() {
        controller.setLinkStateForTest(hid = null, host = null, pending = null)
        controllerField("connectionEvents").set(controller, previousEvents)
        ConnectionManager.resetState()
        Handler.reset()
    }

    @Test fun hardwareHostCompletesPendingIntentAndItsLossReturnsToIdle() {
        ConnectionManager.markConnectPending("AA:01")
        assertEquals(ConnectionState.Preparing("AA:01"), ConnectionManager.state.value)

        controller.setLinkStateForTest(host = BluetoothDevice("AA:01"))
        val connected = ConnectionManager.state.value as ConnectionState.Connected
        assertEquals("AA:01", connected.address)

        controller.setLinkStateForTest(host = null)
        assertEquals(ConnectionState.Idle, ConnectionManager.state.value)
    }

    @Test fun hostThatAppearsWithoutAnyIntentIsStillPublished() {
        controller.setLinkStateForTest(host = BluetoothDevice("AA:02"))
        assertEquals("AA:02", ConnectionManager.connectedAddress)
    }

    @Test fun abortedTransitionShowsTheStillConnectedHostWithoutReconcile() {
        controller.setLinkStateForTest(host = BluetoothDevice("AA:03"))
        ConnectionManager.dispatchForTest(ConnectionEvent.DisconnectRequested("AA:03", "AA:04"))
        assertEquals(ConnectionState.Disconnecting("AA:03", "AA:04"), ConnectionManager.state.value)

        ConnectionManager.dispatchForTest(ConnectionEvent.TransitionAborted)
        assertEquals("AA:03", ConnectionManager.connectedAddress)
    }

    private class NameStore(val names: MutableMap<String, String>) : ConnectionManager.HostStore {
        var lookups = 0
        override fun customName(address: String, defaultName: String?): String {
            lookups++
            return names[address] ?: defaultName ?: address
        }
        override fun save(name: String, address: String) = Unit
        override fun isSppEnabled(address: String) = true
    }

    @Test fun forgettingADeviceDropsItsCachedCustomName() {
        val store = NameStore(mutableMapOf("AA:06" to "Old desk"))
        ConnectionManager.configureHostPolicyForTest(store)
        controller.setLinkStateForTest(host = BluetoothDevice("AA:06"))
        assertEquals("Old desk", (ConnectionManager.state.value as ConnectionState.Connected).name)

        controller.setLinkStateForTest(host = null)
        store.names.remove("AA:06")
        ConnectionCommands(io.github.daoheyan.btyport.ProcessLifecycleStateMachine()).forgetDevice("AA:06")
        controller.setLinkStateForTest(host = BluetoothDevice("AA:06"))
        assertEquals("AA:06", (ConnectionManager.state.value as ConnectionState.Connected).displayName)
    }

    @Test fun nameLookupRunsOnceAndOutsideTheStateLock() {
        val stateLock = ConnectionManager.javaClass.getDeclaredField("stateLock").apply { isAccessible = true }.get(ConnectionManager)
        val store = object : ConnectionManager.HostStore {
            var lookups = 0
            override fun customName(address: String, defaultName: String?): String {
                lookups++
                assertFalse("Name lookup ran under stateLock", Thread.holdsLock(stateLock))
                return "Desk"
            }
            override fun save(name: String, address: String) = Unit
            override fun isSppEnabled(address: String) = true
        }
        ConnectionManager.configureHostPolicyForTest(store)
        controller.setLinkStateForTest(host = BluetoothDevice("AA:07"))
        ConnectionManager.dispatchForTest(ConnectionEvent.ConnectedNameChanged("Desk"))
        assertEquals("Desk", (ConnectionManager.state.value as ConnectionState.Connected).name)
        assertEquals("Cached after the first lookup", 1, store.lookups)
    }

    @Test fun renameUpdatesTheConnectedProjectionAndLaterReprojections() {
        controller.setLinkStateForTest(host = BluetoothDevice("AA:05"))
        ConnectionManager.updateConnectedDeviceName("AA:05", "Desk")
        assertEquals("Desk", (ConnectionManager.state.value as ConnectionState.Connected).name)
        controller.setLinkStateForTest(host = null)
        controller.setLinkStateForTest(host = BluetoothDevice("AA:05"))
        assertEquals("Desk", (ConnectionManager.state.value as ConnectionState.Connected).name)
    }
}
