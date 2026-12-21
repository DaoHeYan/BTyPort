package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice

/**
 * Immutable snapshot of the current HID link, replaced as a whole under
 * `BluetoothController.hidReportSessionLock`.
 *
 * Two layers share one [generation]:
 *  - profile layer: the bound [proxy] (one registration of the HID Device profile);
 *  - host layer: the connected [host] on top of that proxy.
 *
 * Replacing the proxy, connecting a different host, or invalidating registration callbacks bumps
 * [generation]. A [HidDestination] captured from this snapshot therefore matches only while the same
 * proxy, registration generation and host are current, so one comparison guards the report path.
 * Re-publishing the same host address (a duplicate CONNECTED) keeps the generation.
 */
internal class HidLinkSession private constructor(
    val proxy: BluetoothHidDevice?,
    val host: BluetoothDevice?,
    val generation: Long,
) {
    fun withProxy(next: BluetoothHidDevice?): HidLinkSession =
        if (next === proxy) this else HidLinkSession(next, host, generation + 1)

    fun withHost(next: BluetoothDevice?): HidLinkSession = when {
        next?.address != host?.address -> HidLinkSession(proxy, next, generation + 1)
        next === host -> this
        else -> HidLinkSession(proxy, next, generation)
    }

    /** Drops proxy and host together: one swap, one generation bump. */
    fun cleared(): HidLinkSession =
        if (proxy == null && host == null) this else HidLinkSession(null, null, generation + 1)

    /** Earlier registration callbacks and captured destinations become stale. */
    fun invalidated(): HidLinkSession = HidLinkSession(proxy, host, generation + 1)

    /** The destination an input accepted now would be bound to, if a host is connected. */
    fun destination(): HidDestination? = host?.let { HidDestination(it.address, generation) }

    fun accepts(destination: HidDestination): Boolean =
        host?.address == destination.address && generation == destination.generation

    companion object {
        val EMPTY = HidLinkSession(proxy = null, host = null, generation = 0L)
    }
}
