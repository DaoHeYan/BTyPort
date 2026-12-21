package io.github.daoheyan.btyport.connection

import android.annotation.SuppressLint
import io.github.daoheyan.btyport.ProcessLifecycleStateMachine
import io.github.daoheyan.btyport.input.InputRoutes
import io.github.daoheyan.btyport.spp.SppController
import io.github.daoheyan.btyport.spp.SppDeliveryResult
import io.github.daoheyan.btyport.spp.SppTextDeadlines
import io.github.daoheyan.btyport.state.SppSessionId
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Process-level ConnectionManager command endpoint. Calls always target the process
 * [ProcessLifecycleStateMachine]: commands submitted while initializing are recorded as pending
 * intent and applied once transports are ready.
 *
 * HID link ownership goes only through BluetoothController's facade ([BluetoothController.withActiveLink],
 * [BluetoothController.captureActiveLink], [BluetoothController.sendHidReportTo]); this class never
 * touches the report lock or the raw link fields. Connection intent goes through [ConnectionIntents].
 */
@SuppressLint("MissingPermission")
class ConnectionCommands internal constructor(
    private val lifecycle: ProcessLifecycleStateMachine = ProcessLifecycleStateMachine(),
    private val host: Host = NoOpHost,
    private val intents: ConnectionIntents = ConnectionManager.intents,
    private val currentTouchpadMode: () -> Boolean = { BluetoothController.touchpadPtpMode },
) {
    internal interface Host {
        fun onInputActivity()
        fun resume()
        fun shutdown()
    }

    private object NoOpHost : Host {
        override fun onInputActivity() {}
        override fun resume() {}
        override fun shutdown() {}
    }

    fun connect(mac: String): Boolean {
        if (!lifecycle.isAcceptingCommands()) return false
        if (!lifecycle.isRunning()) {
            lifecycle.deferConnect(mac)
            intents.connectPending(mac)
            return true
        }
        return ConnectionManager.connect(mac)
    }

    fun disconnectInOrder(
        disableAutoPair: Boolean,
        nextTargetAddress: String? = null,
        onComplete: (Boolean) -> Unit,
    ) {
        if (!lifecycle.isAcceptingCommands()) {
            onComplete(false)
        } else if (!lifecycle.isRunning()) {
            lifecycle.deferDisconnect(disableAutoPair, nextTargetAddress)
            intents.disconnected(nextTargetAddress)
            onComplete(true)
        } else {
            val generation = lifecycle.readyGeneration()
            ConnectionManager.disconnectInOrder(disableAutoPair, nextTargetAddress,
                resourcesCurrent = { generation != null && lifecycle.readyGeneration() == generation },
                onComplete = onComplete)
        }
    }

    fun configureTouchpadMode(ptp: Boolean): Boolean {
        if (!lifecycle.isAcceptingCommands()) return false
        if (!lifecycle.isRunning()) {
            return lifecycle.deferTouchpadMode(ptp, currentTouchpadMode())
        }
        return BluetoothController.configureTouchpadMode(ptp)
    }

    /** Selection owns SPP cleanup, actual HID observation, descriptor choice and final connect. */
    suspend fun switchTo(mac: String, ptp: Boolean, switching: Boolean): Boolean {
        if (!lifecycle.isAcceptingCommands()) return false
        if (!lifecycle.isRunning()) {
            configureTouchpadMode(ptp)
            return connect(mac)
        }
        val generation = lifecycle.readyGeneration() ?: return false
        return ConnectionManager.switchTo(mac, ptp, switching,
            resourcesCurrent = { lifecycle.readyGeneration() == generation })
    }

    fun reRegisterHidApp() {
        if (lifecycle.isRunning()) BluetoothController.reRegisterHidApp()
    }

    fun ensureHidDescriptor() {
        if (lifecycle.isRunning()) BluetoothController.ensureHidDescriptor()
    }

    fun forgetDevice(mac: String) {
        // The name cache belongs to the UI-visible projection, not to the running transports.
        ConnectionManager.forgetDisplayName(mac)
        if (lifecycle.isAcceptingCommands()) BluetoothController.forgetDevice(mac)
    }

    /** UI rename of the connected host; only the projection's display name changes. */
    fun updateConnectedDeviceName(address: String, displayName: String) =
        ConnectionManager.updateConnectedDeviceName(address, displayName)

    fun resumeService() { host.resume() }
    fun shutdownConnection() { host.shutdown() }

    /** Runs [block] on the active link of this running generation, with the link held stable. */
    private fun <T> onActiveLink(block: (HidDestination) -> T?): T? {
        if (!lifecycle.isRunning()) return null
        return BluetoothController.withActiveLink { hid ->
            if (!lifecycle.isRunning()) null else block(hid)
        }
    }

    fun captureHidDestination(): HidDestination? = onActiveLink { it }

    /** Captures the HID link and, when [need] is given, the SPP session that supports it. */
    internal fun captureDestination(need: SppNeed?): Pair<HidDestination, SppSessionId?>? = onActiveLink { hid ->
        val spp = when (need) {
            null -> return@onActiveLink hid to null
            SppNeed.TEXT -> SppController.captureTextDestination(hid.address)
            SppNeed.TOUCH -> SppController.captureTouchDestination(hid.address)
            SppNeed.MEDIA -> SppController.captureMediaDestination(hid.address)
            SppNeed.EDIT_KEYS -> SppController.captureEditKeyDestination(hid.address)
        } ?: return@onActiveLink null
        hid to spp
    }

    internal fun isCurrent(hid: HidDestination): Boolean = captureHidDestination() == hid

    /** The result confirms local platform acceptance, not host input delivery. */
    fun sendHidReport(reportId: Int, data: ByteArray): Boolean {
        val destination = captureHidDestination() ?: return false
        return sendHidReportTo(destination, reportId, data)
    }

    fun sendHidReportTo(destination: HidDestination, reportId: Int, data: ByteArray): Boolean {
        if (!lifecycle.isRunning()) return false
        val accepted = BluetoothController.sendHidReportTo(destination, reportId, data)
        host.onInputActivity()
        return accepted
    }

    fun sppConnect(automatic: Boolean = false) {
        if (!lifecycle.isRunning()) return
        val dev = BluetoothController.currentHost() ?: return
        if (automatic) SppController.connectAutomatically(dev) else SppController.connect(dev)
    }

    fun sppDisconnect(userInitiated: Boolean = false) {
        // A deferred/closing generation must not close a newer generation's transport.
        if (!lifecycle.isRunning()) return
        if (userInitiated) SppController.disconnectByUser(BluetoothController.currentHost()?.address)
        else SppController.disconnect()
    }

    fun inputRoutes(): InputRoutes = onActiveLink { hid ->
        if (ConnectionManager.connectedAddress != hid.address) return@onActiveLink null
        InputRoutes.resolve(true,
            BluetoothController.ptpDescriptorActive,
            SppController.readyCapabilities(hid.address),
            preferHidPointer = SppController.isPointerFallbackActive(hid.address))
    } ?: InputRoutes.UNAVAILABLE

    fun sppSendMediaKey(key: String): Boolean {
        val accepted = onActiveLink { hid -> SppController.sendMediaKey(hid.address, key) } == true
        if (accepted) host.onInputActivity()
        return accepted
    }

    internal fun sendMediaTo(hid: HidDestination, spp: SppSessionId, key: String): Boolean {
        val accepted = onActiveLink { current ->
            current == hid && SppController.sendMediaKey(hid.address, key, spp)
        } == true
        if (accepted) host.onInputActivity()
        return accepted
    }

    /** Await the captured request directly: caller cancellation reaches the outbox, without
     * an in-process request ID, callback bridge or intermediate Service Job. */
    suspend fun sppSendText(
        text: String,
        expectedDestination: HidDestination? = captureHidDestination(),
        expectedSession: SppSessionId? = null,
    ): SppDeliveryResult = withTimeoutOrNull(SppTextDeadlines.CLIENT_MS) {
        if (!lifecycle.isRunning()) return@withTimeoutOrNull SppDeliveryResult.FAILED
        host.onInputActivity()
        val request = onActiveLink { current ->
            if (expectedDestination == null || current != expectedDestination) null
            else SppController.captureTextRequest(text, expectedDestination.address, expectedSession)
        } ?: return@withTimeoutOrNull SppDeliveryResult.FAILED
        withContext(Dispatchers.IO) { SppController.sendText(request, SppTextDeadlines.SHORT_COMMAND_MS) }
    } ?: SppDeliveryResult.FAILED

    internal suspend fun sppSendKeyAction(
        hid: HidDestination,
        spp: SppSessionId,
        action: Byte,
        count: Int,
    ): SppDeliveryResult {
        if (!lifecycle.isRunning()) return SppDeliveryResult.FAILED
        host.onInputActivity()
        val request = onActiveLink { current ->
            if (current != hid) null else SppController.captureKeyActionRequest(spp, action, count)
        } ?: return SppDeliveryResult.FAILED
        return withContext(Dispatchers.IO) { SppController.sendKeyAction(request) }
    }

    internal fun sppSendTouch(destination: SppSessionId, payload: ByteArray): Boolean {
        val accepted = onActiveLink { current ->
            current.address == destination.address && SppController.sendTouch(payload, destination)
        } == true
        if (lifecycle.isRunning()) host.onInputActivity()
        return accepted
    }

    internal fun sppSupportsFineScroll(destination: SppSessionId): Boolean = onActiveLink { current ->
        current.address == destination.address && SppController.supportsFineScroll(destination)
    } == true
}

/** Connection intent recorded before transports are running; ConnectionManager owns the state. */
internal interface ConnectionIntents {
    fun connectPending(address: String)
    fun disconnected(nextTargetAddress: String?)
}
