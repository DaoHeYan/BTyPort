package io.github.daoheyan.btyport.connection

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import io.github.daoheyan.btyport.BluetoothRuntime
import io.github.daoheyan.btyport.ProcessLifecycleStateMachine
import io.github.daoheyan.btyport.device.DeviceHistoryRepository
import io.github.daoheyan.btyport.spp.SppController
import io.github.daoheyan.btyport.state.ConnectionEvent
import io.github.daoheyan.btyport.state.ConnectionNotice
import io.github.daoheyan.btyport.state.ConnectionState
import io.github.daoheyan.btyport.state.ConnectionStateProjection
import io.github.daoheyan.btyport.state.ConnectionStateReducer
import io.github.daoheyan.btyport.state.SppConnectionStatus
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Serialized command boundary for the HID/SPP connection lifecycle.
 *
 * [state] is a projection: BluetoothController's [BluetoothController.hardware] snapshot is the only
 * source of the connected host and descriptor, and this manager adds the transaction intent
 * (Preparing / Connecting / Disconnecting / Failed) on top. A connected host is therefore always
 * published as Connected once no transition claims it, and an absent host falls back to Idle,
 * without any manual reconciliation step. Only this object changes [state]; UI and Service
 * adapters use the named intent methods below; UI observes through [ConnectionStatus] and commands
 * through [ConnectionCommands].
 */
object ConnectionManager : ConnectionReadModel {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val operation = AtomicLong()
    @Volatile private var installed = false
    private val mutableState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    override val state: StateFlow<ConnectionState> = mutableState.asStateFlow()
    override val sppState: StateFlow<SppConnectionStatus> = SppController.connectionState
    /** Derived at the read boundary; transport owns the only mutable SPP readiness state. */
    override val currentSpp: SppConnectionStatus get() = sppState.value.forConnection(state.value)
    override val connectedAddress: String? get() = (state.value as? ConnectionState.Connected)?.address
    private val mutableNotices = MutableSharedFlow<ConnectionNotice>(extraBufferCapacity = 16)
    override val notices: SharedFlow<ConnectionNotice> = mutableNotices.asSharedFlow()

    // Leaf lock: serializes reduce + projection. Taken only outside HID locks (StateFlow writes
    // run after release so Main.immediate collectors cannot re-enter HID/SPP locks or UI code
    // under this monitor). It never wraps a platform call or SharedPreferences access:
    // names are resolved before entering it and the projection reads only [displayNames].
    private val stateLock = Any()
    private val stateDraining = AtomicBoolean(false)
    private var latestState: ConnectionState = ConnectionState.Idle
    private var latestStateSeq = 0L
    private var publishedStateSeq = 0L
    // Display names resolved for a host; a rename or HID connection refreshes the entry,
    // forgetting the device removes it.
    private val displayNames = HashMap<String, String?>()

    internal interface HostStore {
        fun customName(address: String, defaultName: String?): String
        fun save(name: String, address: String)
        fun isSppEnabled(address: String): Boolean
    }

    private class RepositoryHostStore(
        private val repository: DeviceHistoryRepository,
    ) : HostStore {
        override fun customName(address: String, defaultName: String?): String =
            repository.customName(address, defaultName)
        override fun save(name: String, address: String) = repository.save(name, address)
        override fun isSppEnabled(address: String): Boolean = repository.isSppEnabled(address)
    }

    @Volatile private var hostStore: HostStore? = null
    @Volatile private var startAutoSpp: (BluetoothDevice) -> Unit = ::startAutoSppDefault
    @Volatile private var stopSppOnProblem: () -> Unit = { SppController.disconnect() }

    private fun startAutoSppDefault(device: BluetoothDevice) {
        if (BluetoothRuntime.isRunning()) SppController.connectAutomatically(device)
    }

    internal fun attachContext(context: Context) {
        if (hostStore != null) return
        hostStore = RepositoryHostStore(DeviceHistoryRepository(context.applicationContext))
    }

    @VisibleForTesting
    internal fun configureHostPolicyForTest(
        store: HostStore?,
        autoSpp: (BluetoothDevice) -> Unit = ::startAutoSppDefault,
        stopSpp: () -> Unit = { SppController.disconnect() },
    ) {
        hostStore = store
        startAutoSpp = autoSpp
        stopSppOnProblem = stopSpp
    }

    @VisibleForTesting
    internal fun resetHostPolicyForTest() {
        hostStore = null
        startAutoSpp = ::startAutoSppDefault
        stopSppOnProblem = { SppController.disconnect() }
    }

    @VisibleForTesting
    internal fun dispatchForTest(event: ConnectionEvent) = dispatch(event)

    /** The only state transition entry: reduce the intent, then project it onto hardware truth. */
    private fun dispatch(event: ConnectionEvent?) {
        // Platform name and SharedPreferences lookups happen here, before the leaf lock.
        BluetoothController.hardware.value.connectedAddress?.let(::resolveDisplayName)
        synchronized(stateLock) {
            val reduced = if (event == null) latestState
                else ConnectionStateReducer.reduce(latestState, event)
            val hardware = BluetoothController.hardware.value
            // A host that changed after the lookup above projects without a name (the address is
            // shown) until its own hardwareChanged/HidConnected dispatch resolves it.
            val next = ConnectionStateProjection.project(reduced, hardware) { displayNames[it] }
            if (next != latestState) {
                latestState = next
                latestStateSeq++
            }
        }
        drainState()
    }

    private fun drainState() {
        while (true) {
            if (!stateDraining.compareAndSet(false, true)) return
            try {
                while (true) {
                    val target = synchronized(stateLock) {
                        if (latestStateSeq == publishedStateSeq) null
                        else {
                            publishedStateSeq = latestStateSeq
                            latestState
                        }
                    } ?: break
                    mutableState.value = target
                }
            } finally {
                stateDraining.set(false)
            }
            if (synchronized(stateLock) { latestStateSeq == publishedStateSeq }) return
        }
    }

    /** Hardware changed: re-project the current intent. */
    private fun recompute() = dispatch(null)

    /** Fills the cache for [address] outside [stateLock]; an entry written meanwhile wins. */
    private fun resolveDisplayName(address: String) {
        if (synchronized(stateLock) { displayNames.containsKey(address) }) return
        val host = BluetoothController.currentHost()?.takeIf { it.address == address }
        val rawName = host?.let { try { it.name } catch (_: SecurityException) { null } }
        val name = hostStore?.customName(address, rawName) ?: rawName
        synchronized(stateLock) { displayNames.putIfAbsent(address, name) }
    }

    /** A forgotten device must not reconnect under its old custom name. */
    internal fun forgetDisplayName(address: String) {
        synchronized(stateLock) { displayNames.remove(address) }
    }

    internal fun publish(notice: ConnectionNotice) {
        mutableNotices.tryEmit(notice)
    }

    // --- Named intents (replace direct event dispatch from UI / Service code) ---

    /** Deferred-connection intent recorded before transports run, as used by [ConnectionCommands]. */
    internal val intents: ConnectionIntents = object : ConnectionIntents {
        override fun connectPending(address: String) = markConnectPending(address)
        override fun disconnected(nextTargetAddress: String?) = dispatch(
            if (nextTargetAddress == null) ConnectionEvent.HidDisconnected
            else ConnectionEvent.ConnectRequested(nextTargetAddress, hardwareReady = false)
        )
    }

    /** A selection that will connect once the Service binding / transports are ready. */
    fun markConnectPending(address: String) =
        dispatch(ConnectionEvent.ConnectRequested(address, hardwareReady = false))

    /** Shutdown detached the current link; the next same-MAC connection is a new session. */
    internal fun markDisconnecting(currentAddress: String?) =
        dispatch(ConnectionEvent.DisconnectRequested(currentAddress, nextTargetAddress = null))

    /** Runtime stopped: no intent or cached display name survives. */
    internal fun resetState() {
        synchronized(stateLock) { displayNames.clear() }
        dispatch(ConnectionEvent.Reset)
    }

    fun updateConnectedDeviceName(address: String, displayName: String) {
        synchronized(stateLock) { displayNames[address] = displayName }
        if (connectedAddress == address) dispatch(ConnectionEvent.ConnectedNameChanged(displayName))
    }

    /** A transition could not complete; drop its intent so the projection shows hardware truth. */
    private fun abortTransition() = dispatch(ConnectionEvent.TransitionAborted)

    /** The Service acquires an endpoint before initializing transports. Wiring is private
     * and process-wide; callers cannot create an unwired command session. */
    internal fun createCommands(
        lifecycle: ProcessLifecycleStateMachine = ProcessLifecycleStateMachine(),
        host: ConnectionCommands.Host,
    ): ConnectionCommands {
        install()
        return ConnectionCommands(lifecycle = lifecycle, host = host)
    }

    private val controllerEvents = object : BluetoothController.ConnectionEvents {
        override fun disconnectSpp() = SppController.disconnect()
        override fun bluetoothUnavailable() {
            operation.incrementAndGet()
            resetState()
        }
        override fun hardwareChanged() = recompute()
        override fun hidConnected(hid: android.bluetooth.BluetoothHidDevice, device: BluetoothDevice) {
            val name = try { device.name } catch (_: SecurityException) { null }
            onHidConnected(device, name)
        }
        override fun aclConnectedForActiveHost(device: BluetoothDevice) = onAclConnectedForActiveHost(device)
        override fun hidDisconnected() = dispatch(ConnectionEvent.HidDisconnected)
        override fun transitionAborted() = abortTransition()
        override fun connectionProblem(message: String) = onConnectionProblem(message)
    }

    private fun install() {
        synchronized(this) {
            if (installed) return
            BluetoothController.installConnectionEvents(controllerEvents)
            SppController.setStatusListener { publish(ConnectionNotice.SppStatus(it)) }
            installed = true
        }
        // A host that connected before installation is projected now.
        recompute()
    }

    internal fun onHidConnected(device: BluetoothDevice, rawName: String?) {
        val store = hostStore
        val displayName = store?.customName(device.address, rawName) ?: rawName
        store?.save(displayName ?: device.address, device.address)
        synchronized(stateLock) { displayNames[device.address] = displayName }
        dispatch(ConnectionEvent.HidConnected(device.address, displayName, BluetoothController.ptpDescriptorActive))

        // Skip automatic SPP when disabled per device (HID-only hosts) to avoid 8s timeouts.
        if (store != null && !store.isSppEnabled(device.address)) {
            Log.i("SPP", "裝置 ${device.address} 已停用 SPP，跳過自動連線")
            return
        }
        Log.i("SPP", "HID 已連線，立即建立 SPP")
        startAutoSpp(device)
    }

    internal fun onAclConnectedForActiveHost(device: BluetoothDevice) {
        val store = hostStore
        if (store != null && !store.isSppEnabled(device.address)) return
        Log.i("SPP", "偵測到新藍牙 ACL 連線且目前主機在線，嘗試建立 SPP")
        startAutoSpp(device)
    }

    internal fun onConnectionProblem(message: String) {
        stopSppOnProblem()
        dispatch(ConnectionEvent.Problem(message))
    }

    fun connect(address: String): Boolean {
        operation.incrementAndGet()
        dispatch(
            ConnectionEvent.ConnectRequested(address, BluetoothController.isReadyForConnect)
        )
        val accepted = BluetoothController.connect(address)
        if (!accepted) abortTransition()
        return accepted
    }

    fun disconnectInOrder(
        disableAutoPair: Boolean,
        nextTargetAddress: String? = null,
        resourcesCurrent: () -> Boolean = { true },
        onComplete: (Boolean) -> Unit,
    ) {
        val operationId = operation.incrementAndGet()
        val host = BluetoothController.hostDevice
        if (host == null && !SppController.isConnected() && nextTargetAddress != null) {
            dispatch(
                ConnectionEvent.ConnectRequested(nextTargetAddress, hardwareReady = false)
            )
        } else {
            dispatch(
                ConnectionEvent.DisconnectRequested(
                    currentAddress = host?.address,
                    nextTargetAddress = nextTargetAddress,
                )
            )
        }

        val completed = AtomicBoolean(false)
        lateinit var timeout: Runnable
        fun finish(sppClean: Boolean) {
            mainHandler.post {
                if (!completed.compareAndSet(false, true)) return@post
                mainHandler.removeCallbacks(timeout)
                val current = operation.get() == operationId
                var canContinue = current && sppClean && resourcesCurrent()
                val liveHost = BluetoothController.hostDevice
                if (canContinue) {
                    when {
                        host != null && (liveHost == null || liveHost.address == host.address) -> {
                            BluetoothController.disconnect(host, disableAutoPair)
                        }
                        host != null && liveHost != null -> {
                            // Host changed (A -> B) during SPP close: do not tear down B or leave DisconnectRequested(A) stuck.
                            abortTransition()
                            canContinue = false
                        }
                        host == null && liveHost == null -> {
                            if (disableAutoPair || nextTargetAddress == null) {
                                BluetoothController.cancelPendingConnect(
                                    disableAutoPair = disableAutoPair,
                                    nextTargetAddress = nextTargetAddress,
                                )
                            }
                        }
                        host == null && liveHost != null && nextTargetAddress == null -> {
                            BluetoothController.disconnect(liveHost, disableAutoPair)
                        }
                        // host == null && liveHost != null && nextTargetAddress != null:
                        // switchTo() intentionally preserves a late live host and aborts after return.
                    }
                    if (canContinue && liveHost == null && nextTargetAddress == null) {
                        dispatch(ConnectionEvent.HidDisconnected)
                    }
                }
                if (current && resourcesCurrent() && !sppClean) abortTransition()
                onComplete(canContinue)
            }
        }

        timeout = Runnable {
            Log.w(TAG, "SPP close exceeded switch deadline; aborting HID transition")
            finish(sppClean = false)
        }
        mainHandler.postDelayed(timeout, CONNECTION_TRANSITION_TIMEOUT_MS)
        SppController.disconnectWithResult { sppClean -> finish(sppClean) }
    }

    /** Main-thread transaction. The SPP-close suspension revalidates both selection and Service owner. */
    internal suspend fun switchTo(
        address: String,
        ptp: Boolean,
        switching: Boolean,
        resourcesCurrent: () -> Boolean,
        startConnect: (String) -> Boolean = ::connect,
    ): Boolean {
        if (!resourcesCurrent()) return false
        val previousPending = BluetoothController.pendingConnectAddress
        val needsSwitch = switching || BluetoothController.hostDevice != null || previousPending != null
        var transitionId: Long? = null
        fun current() = transitionId == operation.get() && resourcesCurrent()
        try {
            val clean = suspendCancellableCoroutine { continuation ->
                disconnectInOrder(true, address, resourcesCurrent) { closed ->
                    if (continuation.isActive) continuation.resume(closed)
                }
                val id = operation.get()
                transitionId = id
                continuation.invokeOnCancellation {
                    if (operation.compareAndSet(id, id + 1)) mainHandler.post {
                        if (operation.get() == id + 1 && resourcesCurrent()) abortTransition()
                    }
                }
            }
            if (!clean || !current()) return false
            // Do not tear down a late/replacement live host over a newly opened SPP link.
            if (BluetoothController.hostDevice != null ||
                BluetoothController.pendingConnectAddress?.let { it != previousPending } == true) {
                abortTransition()
                return false
            }
            BluetoothController.configureTouchpadMode(ptp)
            Log.i(TAG, "HID_SWITCH target=$address switching=$needsSwitch")
            // Retain the documented MIUI switch rescue whenever an old link or target existed.
            if (needsSwitch) BluetoothController.reRegisterHidApp()
            else BluetoothController.ensureHidDescriptor()
            return startConnect(address)
        } finally {
            transitionId?.let { id ->
                if (operation.compareAndSet(id, id + 1) && resourcesCurrent()) abortTransition()
            }
        }
    }

    private const val TAG = "ConnectionManager"
    private const val CONNECTION_TRANSITION_TIMEOUT_MS = 2_000L
}
