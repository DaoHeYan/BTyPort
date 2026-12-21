package io.github.daoheyan.btyport.connection

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import androidx.annotation.VisibleForTesting
import io.github.daoheyan.btyport.BluetoothService

/**
 * Activity-owned Service binding: the UI's only command channel ([commands]).
 *
 * Every connect, disconnect or unbind starts a new [bindingGeneration]. The Service hands out one
 * process-wide [ConnectionCommands] instance, so instance identity alone cannot tell a rebinding
 * apart; inputs captured under an earlier generation ([InputDestination]) stay retired even when
 * the same instance comes back. This guards the binding lifetime only; whether the HID link is
 * still the same host is checked separately by [HidDestination.generation].
 */
class BtServiceBinding(private val appContext: Context) {
    interface Listener {
        fun onServiceBindingChanged(bound: Boolean) {}
    }

    /** One bound endpoint: the commands and the binding generation they were delivered in. */
    internal class Endpoint(val commands: ConnectionCommands, val generation: Long)

    private val listeners = mutableListOf<Listener>()
    private val endpointLock = Any()
    @Volatile private var endpoint: Endpoint? = null

    /** Monotonic; changes on every binding transition, including a rebind to the same commands. */
    @Volatile var bindingGeneration: Long = 0L
        private set

    val commands: ConnectionCommands? get() = endpoint?.commands
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) =
            onConnected((binder as? BluetoothService.LocalBinder)?.commands)
        override fun onServiceDisconnected(name: ComponentName?) = onDisconnected()
    }

    @VisibleForTesting
    internal fun onConnected(delivered: ConnectionCommands?) {
        replaceEndpoint(delivered)
        listeners.toList().forEach { it.onServiceBindingChanged(isBound()) }
    }

    @VisibleForTesting
    internal fun onDisconnected() {
        replaceEndpoint(null)
        listeners.toList().forEach { it.onServiceBindingChanged(false) }
    }

    private fun replaceEndpoint(delivered: ConnectionCommands?) = synchronized(endpointLock) {
        val generation = bindingGeneration + 1
        endpoint = delivered?.let { Endpoint(it, generation) }
        bindingGeneration = generation
    }

    /** The commands and generation an input is bound to, read as one snapshot. */
    internal fun captureEndpoint(): Endpoint? = endpoint

    internal fun isSameBinding(expectedCommands: ConnectionCommands, expectedGeneration: Long): Boolean =
        endpoint?.let { it.commands === expectedCommands && it.generation == expectedGeneration } == true

    fun bind() {
        if (bound) return
        try {
            bound = appContext.bindService(Intent(appContext, BluetoothService::class.java), connection, Context.BIND_AUTO_CREATE)
            if (!bound) Log.w(TAG, "bindService returned false")
        } catch (e: SecurityException) { Log.e(TAG, "Service binding permission denied", e) }
    }

    fun unbind() {
        replaceEndpoint(null)
        if (!bound) return
        bound = false
        try { appContext.unbindService(connection) }
        catch (e: IllegalArgumentException) { Log.w(TAG, "Service binding already removed", e) }
    }

    fun isBound(): Boolean = commands != null
    fun addListener(listener: Listener) { if (listener !in listeners) listeners += listener }
    fun removeListener(listener: Listener) { listeners.remove(listener) }

    private companion object { const val TAG = "BtServiceBinding" }
}
