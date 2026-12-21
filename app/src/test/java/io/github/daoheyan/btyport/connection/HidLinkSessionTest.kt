package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import org.junit.Assert.*
import org.junit.Test

class HidLinkSessionTest {
    private val proxy = BluetoothHidDevice()
    private val host = BluetoothDevice("AA:BB:CC:DD:EE:01")

    @Test fun replacingProxyOrHostAddressStartsANewGeneration() {
        val bound = HidLinkSession.EMPTY.withProxy(proxy)
        assertEquals(1, bound.generation)
        assertSame("Same proxy is not a new registration", bound, bound.withProxy(proxy))

        val connected = bound.withHost(host)
        assertEquals(2, connected.generation)
        val destination = checkNotNull(connected.destination())
        assertTrue(connected.accepts(destination))

        assertFalse("Another proxy invalidates captured input", connected.withProxy(BluetoothHidDevice()).accepts(destination))
        assertFalse("Another host invalidates captured input",
            connected.withHost(BluetoothDevice("AA:BB:CC:DD:EE:02")).accepts(destination))
        assertFalse("Callback invalidation invalidates captured input", connected.invalidated().accepts(destination))
        assertFalse("Losing the host invalidates captured input", connected.withHost(null).accepts(destination))
    }

    @Test fun republishingTheSameHostAddressKeepsTheGeneration() {
        val connected = HidLinkSession.EMPTY.withProxy(proxy).withHost(host)
        val duplicate = connected.withHost(BluetoothDevice(host.address))
        assertEquals(connected.generation, duplicate.generation)
        assertTrue(duplicate.accepts(checkNotNull(connected.destination())))
        assertSame(connected, connected.withHost(host))
    }

    @Test fun noHostMeansNoDestination() {
        assertNull(HidLinkSession.EMPTY.withProxy(proxy).destination())
    }
}
