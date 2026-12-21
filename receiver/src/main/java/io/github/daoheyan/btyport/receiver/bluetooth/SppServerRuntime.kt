package io.github.daoheyan.btyport.receiver.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.daoheyan.btyport.receiver.R
import io.github.daoheyan.btyport.receiver.ReceiverLocales
import io.github.daoheyan.btyport.receiver.ime.ReceiverImeState
import io.github.daoheyan.btyport.receiver.ime.ImeEditorBridge
import io.github.daoheyan.btyport.receiver.protocol.SppReceiverSession
import io.github.daoheyan.btyport.receiver.state.ReceiverConnectionStatus
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the secure RFCOMM server socket and exactly one active receiver session.
 *
 * [ioExecutor] only accepts; sessions run one at a time on [sessionExecutor]. A new
 * authorized connection replaces the current one at once, like the Linux receivers, so a
 * sender that reconnects is not held behind a half-open session until its idle deadline.
 * Watchdogs run independently and
 * enforce their deadlines by closing the affected socket, which is the only reliable
 * way to release a blocked Bluetooth read, write, or accept call.
 */
@SuppressLint("MissingPermission")
class SppServerRuntime(
    context: Context,
    private val adapter: BluetoothAdapter,
    private val stateSink: (ReceiverConnectionStatus, String?) -> Unit,
) {
    private val appContext = context.applicationContext
    private val allowList = ReceiverAllowList(appContext)
    private val lock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BTyPort-SPP-server")
    }
    private val sessionExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BTyPort-SPP-session")
    }
    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "BTyPort-SPP-watchdog")
    }
    private val teardownExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BTyPort-SPP-teardown")
    }
    private val socketCloseExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BTyPort-SPP-close").apply { isDaemon = true }
    }

    private var running = false
    private var started = false
    private var stopRequested = false
    private var lifecycleGeneration = 0L
    private var sessionGeneration = 0L
    private val statusState = StatusState()
    private var activeServerSocket: BluetoothServerSocket? = null
    private var activePeerSocket: BluetoothSocket? = null
    /** Accepted and waiting for the previous session to unwind; a newer accept replaces it. */
    private var pendingPeerSocket: BluetoothSocket? = null

    fun start() {
        val generation = synchronized(lock) {
            check(!started && !stopRequested) {
                "SppServerRuntime instances may only be started once"
            }
            started = true
            running = true
            lifecycleGeneration += 1
            lifecycleGeneration
        }
        ioExecutor.execute { runAcceptLoop(generation) }
    }

    fun stop() {
        val resources = synchronized(lock) {
            if (stopRequested) return
            stopRequested = true
            running = false
            lifecycleGeneration += 1
            sessionGeneration += 1
            val result = Triple(activeServerSocket, activePeerSocket, pendingPeerSocket)
            activeServerSocket = null
            activePeerSocket = null
            pendingPeerSocket = null
            result
        }
        watchdogExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        sessionExecutor.shutdownNow()
        socketCloseExecutor.shutdown()
        teardownExecutor.execute {
            try {
                resources.third?.closeQuietly()
                resources.second?.closeQuietly()
                resources.first?.closeQuietly()
            } finally {
                teardownExecutor.shutdown()
            }
        }
    }

    private fun runAcceptLoop(generation: Long) {
        var retryDelayMs = INITIAL_RETRY_DELAY_MS
        try {
            while (isLifecycleActive(generation)) {
                if (!prerequisitesRemainValid(generation)) return

                var serverSocket: BluetoothServerSocket? = null
                var prerequisiteWatchdog: ScheduledFuture<*>? = null
                try {
                    val openedServer = adapter.listenUsingRfcommWithServiceRecord(
                        SERVICE_RECORD_NAME,
                        SPP_UUID,
                    )
                    if (!installServerSocket(generation, openedServer)) {
                        openedServer.closeQuietly()
                        return
                    }
                    serverSocket = openedServer
                    prerequisiteWatchdog = watchdogExecutor.scheduleWithFixedDelay(
                        {
                            if (
                                isServerCurrent(generation, openedServer) &&
                                !prerequisitesRemainValid(generation)
                            ) {
                                openedServer.closeQuietly()
                            }
                        },
                        PREREQUISITE_CHECK_INTERVAL_MS,
                        PREREQUISITE_CHECK_INTERVAL_MS,
                        TimeUnit.MILLISECONDS,
                    )

                    retryDelayMs = INITIAL_RETRY_DELAY_MS
                    publish(generation, ReceiverConnectionStatus.LISTENING)
                    while (isLifecycleActive(generation)) {
                        val peerSocket = openedServer.accept()
                        if (!isLifecycleActive(generation)) {
                            peerSocket.closeQuietly()
                            return
                        }

                        try {
                            val peer = peerSocket.remoteDevice
                            if (!isAuthorized(peer)) {
                                Log.w(TAG, "Rejected RFCOMM connection from an unauthorized peer")
                                peerSocket.closeQuietly()
                                continue
                            }

                            handOff(generation, peerSocket, peer)
                        } catch (error: SecurityException) {
                            peerSocket.closeQuietly()
                            throw error
                        }
                    }
                } catch (_: SecurityException) {
                    publish(generation, ReceiverConnectionStatus.NEEDS_PERMISSION)
                    return
                } catch (error: IOException) {
                    if (!isLifecycleActive(generation)) return
                    if (!prerequisitesRemainValid(generation)) return
                    Log.w(TAG, "RFCOMM listener failed; retrying", error)
                    publish(generation, ReceiverConnectionStatus.ERROR)
                } finally {
                    prerequisiteWatchdog?.cancel(true)
                    serverSocket?.let { clearServerSocket(generation, it) }
                    serverSocket?.closeQuietly()
                }

                if (!waitForRetry(generation, retryDelayMs)) return
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_RETRY_DELAY_MS)
            }
        } finally {
            finishLifecycle(generation)
        }
    }

    /** Retires the current and any waiting session, then queues [socket] behind them. */
    private fun handOff(lifecycle: Long, socket: BluetoothSocket, peer: BluetoothDevice) {
        val replaced = synchronized(lock) {
            if (!running || lifecycleGeneration != lifecycle) null
            else {
                val result = activePeerSocket to pendingPeerSocket
                // Retiring the generation makes the old session stale before its read unwinds:
                // it can no longer deliver text or publish state.
                if (activePeerSocket != null) sessionGeneration += 1
                activePeerSocket = null
                pendingPeerSocket = socket
                result
            }
        } ?: run {
            socket.closeQuietly()
            return
        }
        replaced.second?.let { oldPending ->
            scheduleSocketClose(socketCloseExecutor) { oldPending.closeQuietly() }
        }
        replaced.first?.let { oldActive ->
            Log.i(TAG, "A new RFCOMM connection replaces the current session")
            scheduleSocketClose(socketCloseExecutor) { oldActive.closeQuietly() }
        }
        try {
            sessionExecutor.execute { runQueuedSession(lifecycle, socket, peer) }
        } catch (_: RejectedExecutionException) {
            socket.closeQuietly()
        }
    }

    private fun runQueuedSession(lifecycle: Long, socket: BluetoothSocket, peer: BluetoothDevice) {
        val current = synchronized(lock) {
            running && lifecycleGeneration == lifecycle && pendingPeerSocket === socket
        }
        if (!current) {
            socket.closeQuietly()
            return
        }
        try {
            runPeerSession(lifecycle, socket, peer)
        } catch (_: SecurityException) {
            synchronized(lock) {
                if (pendingPeerSocket === socket) pendingPeerSocket = null
            }
            socket.closeQuietly()
            publish(lifecycle, ReceiverConnectionStatus.NEEDS_PERMISSION)
            return
        }
        synchronized(lock) {
            if (activePeerSocket == null && pendingPeerSocket == null) {
                statusState.postSessionStatus()?.let {
                    publish(lifecycle, it)
                }
            }
        }
    }

    private fun runPeerSession(
        lifecycle: Long,
        socket: BluetoothSocket,
        peer: BluetoothDevice,
    ) {
        val peerLabel = peerLabel(peer)
        val session = installPeerSocket(lifecycle, socket) ?: run {
            socket.closeQuietly()
            return
        }
        val timing = SessionTiming(acceptedAtMs = SystemClock.elapsedRealtime())
        publishSession(lifecycle, session, socket, ReceiverConnectionStatus.HANDSHAKING, peerLabel)

        val watchdog = try {
            watchdogExecutor.scheduleWithFixedDelay(
                {
                    enforceSessionWatchdogs(
                        lifecycle = lifecycle,
                        session = session,
                        socket = socket,
                        peer = peer,
                        timing = timing,
                    )
                },
                SESSION_WATCHDOG_INTERVAL_MS,
                SESSION_WATCHDOG_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        } catch (_: RuntimeException) {
            socket.closeQuietly()
            clearPeerSocket(lifecycle, session, socket)
            return
        }

        try {
            SppReceiverSession(
                input = socket.inputStream,
                output = socket.outputStream,
                captureTextTarget = {
                    ImeEditorBridge.captureTarget {
                        isSessionCurrent(lifecycle, session, socket) && isAuthorized(peer)
                    }
                },
                captureEditTarget = {
                    ImeEditorBridge.captureEditTarget {
                        isSessionCurrent(lifecycle, session, socket) && isAuthorized(peer)
                    }
                },
                observer = object : SppReceiverSession.Observer {
                    override fun onEstablished() {
                        val now = SystemClock.elapsedRealtime()
                        timing.establishedAtMs.set(now)
                        timing.lastEstablishedFrameAtMs.set(now)
                        publishSession(
                            lifecycle,
                            session,
                            socket,
                            ReceiverConnectionStatus.CONNECTED,
                            peerLabel,
                        )
                    }

                    override fun onEstablishedFrame() {
                        timing.lastEstablishedFrameAtMs.set(SystemClock.elapsedRealtime())
                    }

                    override fun onWriteStarted() {
                        timing.writeStartedAtMs.set(SystemClock.elapsedRealtime())
                    }

                    override fun onWriteFinished() {
                        timing.writeStartedAtMs.set(NOT_STARTED)
                    }
                },
            ).run()
        } catch (error: IOException) {
            if (isSessionCurrent(lifecycle, session, socket) && !timing.closeRequested.get()) {
                Log.w(TAG, "RFCOMM peer session ended after an I/O or protocol error", error)
            }
        } catch (error: RuntimeException) {
            if (isSessionCurrent(lifecycle, session, socket) && !timing.closeRequested.get()) {
                Log.e(TAG, "RFCOMM peer session ended after an internal delivery error", error)
            }
        } finally {
            watchdog.cancel(true)
            clearPeerSocket(lifecycle, session, socket)
            socket.closeQuietly()
        }
    }

    private fun enforceSessionWatchdogs(
        lifecycle: Long,
        session: Long,
        socket: BluetoothSocket,
        peer: BluetoothDevice,
        timing: SessionTiming,
    ) {
        if (!isSessionCurrent(lifecycle, session, socket)) return

        if (!hasBluetoothPermission()) {
            publishSession(lifecycle, session, socket, ReceiverConnectionStatus.NEEDS_PERMISSION)
            requestSessionClose(socket, timing, "Bluetooth permission was revoked")
            return
        }
        if (!ReceiverImeState.isCurrent(appContext)) {
            publishSession(
                lifecycle,
                session,
                socket,
                ReceiverConnectionStatus.NEEDS_INPUT_METHOD,
            )
            requestSessionClose(socket, timing, "BTyPort Receiver is no longer the current IME")
            return
        }

        try {
            if (!adapter.isEnabled) {
                publishSession(lifecycle, session, socket, ReceiverConnectionStatus.NEEDS_BLUETOOTH)
                requestSessionClose(socket, timing, "Bluetooth was disabled")
                return
            }
            if (!isAuthorized(peer)) {
                requestSessionClose(socket, timing, "Peer input authorization was revoked")
                return
            }
        } catch (_: SecurityException) {
            publishSession(lifecycle, session, socket, ReceiverConnectionStatus.NEEDS_PERMISSION)
            requestSessionClose(socket, timing, "Bluetooth permission was revoked")
            return
        }

        val now = SystemClock.elapsedRealtime()
        val writeStarted = timing.writeStartedAtMs.get()
        val established = timing.establishedAtMs.get()
        val lastFrame = timing.lastEstablishedFrameAtMs.get()
        when (
            ReceiverTimingPolicy.expiredDeadline(
                nowMs = now,
                acceptedAtMs = timing.acceptedAtMs,
                establishedAtMs = established.takeUnless { it == NOT_STARTED },
                lastEstablishedFrameAtMs = lastFrame.takeUnless { it == NOT_STARTED },
                writeStartedAtMs = writeStarted.takeUnless { it == NOT_STARTED },
            )
        ) {
            ReceiverTimingPolicy.ExpiredDeadline.WRITE ->
                requestSessionClose(
                    socket,
                    timing,
                    "RFCOMM write exceeded ${ReceiverTimingPolicy.WRITE_TIMEOUT_MS}ms",
                )

            ReceiverTimingPolicy.ExpiredDeadline.HELLO ->
                requestSessionClose(
                    socket,
                    timing,
                    "HELLO was not received within ${ReceiverTimingPolicy.HELLO_TIMEOUT_MS}ms",
                )

            ReceiverTimingPolicy.ExpiredDeadline.ESTABLISHED_IDLE ->
                requestSessionClose(
                    socket,
                    timing,
                    "Established session was idle for more than " +
                        "${ReceiverTimingPolicy.ESTABLISHED_IDLE_TIMEOUT_MS}ms",
                )

            null -> Unit
        }
    }

    private fun requestSessionClose(
        socket: BluetoothSocket,
        timing: SessionTiming,
        reason: String,
    ) {
        if (!timing.closeRequested.compareAndSet(false, true)) return
        Log.w(TAG, reason)
        socket.closeQuietly()
    }

    private fun prerequisitesRemainValid(generation: Long): Boolean {
        if (!isLifecycleActive(generation)) return false
        if (!hasBluetoothPermission()) {
            publish(generation, ReceiverConnectionStatus.NEEDS_PERMISSION)
            return false
        }
        if (!ReceiverImeState.isCurrent(appContext)) {
            publish(generation, ReceiverConnectionStatus.NEEDS_INPUT_METHOD)
            return false
        }

        return try {
            if (!adapter.isEnabled) {
                publish(generation, ReceiverConnectionStatus.NEEDS_BLUETOOTH)
                false
            } else if (adapter.bondedDevices.isEmpty()) {
                publish(generation, ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE)
                false
            } else {
                true
            }
        } catch (_: SecurityException) {
            publish(generation, ReceiverConnectionStatus.NEEDS_PERMISSION)
            false
        }
    }

    private fun isBonded(device: BluetoothDevice): Boolean =
        device.bondState == BluetoothDevice.BOND_BONDED

    private fun isAuthorized(device: BluetoothDevice): Boolean = try {
        isBonded(device) && allowList.contains(device.address)
    } catch (_: SecurityException) {
        false
    }

    private fun peerLabel(device: BluetoothDevice): String = try {
        device.name?.takeIf(String::isNotBlank) ?: device.address
    } catch (_: SecurityException) {
        ReceiverLocales.getString(appContext, R.string.peer_trusted_device)
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED

    private fun installServerSocket(
        generation: Long,
        socket: BluetoothServerSocket,
    ): Boolean = synchronized(lock) {
        if (!running || lifecycleGeneration != generation || activeServerSocket != null) {
            false
        } else {
            activeServerSocket = socket
            true
        }
    }

    private fun clearServerSocket(generation: Long, socket: BluetoothServerSocket) {
        synchronized(lock) {
            if (lifecycleGeneration == generation && activeServerSocket === socket) {
                activeServerSocket = null
            }
        }
    }

    private fun isServerCurrent(generation: Long, socket: BluetoothServerSocket): Boolean =
        synchronized(lock) {
            running && lifecycleGeneration == generation && activeServerSocket === socket
        }

    private fun installPeerSocket(lifecycle: Long, socket: BluetoothSocket): Long? =
        synchronized(lock) {
            if (
                !running ||
                lifecycleGeneration != lifecycle ||
                activePeerSocket != null ||
                pendingPeerSocket !== socket
            ) {
                null
            } else {
                // Keep the socket pending through peerLabel() so replacement/stop can
                // still find it, then promote it atomically with the generation claim.
                pendingPeerSocket = null
                sessionGeneration += 1
                activePeerSocket = socket
                sessionGeneration
            }
        }

    private fun clearPeerSocket(lifecycle: Long, session: Long, socket: BluetoothSocket) {
        synchronized(lock) {
            if (
                running &&
                lifecycleGeneration == lifecycle &&
                sessionGeneration == session &&
                activePeerSocket === socket
            ) {
                activePeerSocket = null
            }
        }
    }

    private fun isSessionCurrent(
        lifecycle: Long,
        session: Long,
        socket: BluetoothSocket,
    ): Boolean = synchronized(lock) {
        running &&
            lifecycleGeneration == lifecycle &&
            sessionGeneration == session &&
            activePeerSocket === socket
    }

    private fun isLifecycleActive(generation: Long): Boolean = synchronized(lock) {
        running && lifecycleGeneration == generation
    }

    private fun publish(
        generation: Long,
        status: ReceiverConnectionStatus,
        peerLabel: String? = null,
    ) {
        val resourcesToClose = synchronized(lock) {
            if (!isLifecycleActive(generation)) return
            val hasPeer = activePeerSocket != null || pendingPeerSocket != null
            if (!statusState.onListenerStatus(status, hasPeer)) return
            val resources = if (statusState.prerequisiteFailed) {
                latchPrerequisiteFailureLocked()
            } else {
                null
            }
            stateSink(status, peerLabel)
            resources
        }
        resourcesToClose?.closeAllQuietly()
    }

    private fun publishSession(
        lifecycle: Long,
        session: Long,
        socket: BluetoothSocket,
        status: ReceiverConnectionStatus,
        peerLabel: String? = null,
    ) {
        val resourcesToClose = synchronized(lock) {
            if (!isSessionCurrent(lifecycle, session, socket)) return
            if (!statusState.onSessionStatus(status)) return
            val resources = if (statusState.prerequisiteFailed) {
                latchPrerequisiteFailureLocked()
            } else {
                null
            }
            stateSink(status, peerLabel)
            resources
        }
        resourcesToClose?.closeAllQuietly()
    }

    /**
     * Marks this runtime instance terminally failed on a prerequisite loss while
     * leaving [lifecycleGeneration] untouched so [finishLifecycle] still shuts
     * down the executors once the listener loop unwinds.
     */
    private fun latchPrerequisiteFailureLocked(): Triple<BluetoothServerSocket?, BluetoothSocket?, BluetoothSocket?> {
        running = false
        sessionGeneration += 1
        val result = Triple(activeServerSocket, activePeerSocket, pendingPeerSocket)
        activeServerSocket = null
        activePeerSocket = null
        pendingPeerSocket = null
        return result
    }

    private fun waitForRetry(generation: Long, delayMs: Long): Boolean {
        try {
            Thread.sleep(delayMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return isLifecycleActive(generation)
    }

    private fun finishLifecycle(generation: Long) {
        val resources = synchronized(lock) {
            if (lifecycleGeneration != generation) return
            running = false
            lifecycleGeneration += 1
            sessionGeneration += 1
            val result = Triple(activeServerSocket, activePeerSocket, pendingPeerSocket)
            activeServerSocket = null
            activePeerSocket = null
            pendingPeerSocket = null
            result
        }
        resources.closeAllQuietly()
        watchdogExecutor.shutdownNow()
        sessionExecutor.shutdownNow()
        socketCloseExecutor.shutdown()
        ioExecutor.shutdown()
    }

    private fun Triple<BluetoothServerSocket?, BluetoothSocket?, BluetoothSocket?>.closeAllQuietly() {
        third?.closeQuietly()
        second?.closeQuietly()
        first?.closeQuietly()
    }

    private fun BluetoothSocket.closeQuietly() {
        try {
            close()
        } catch (_: IOException) {
            // Closing is best-effort; its purpose is to release blocked Bluetooth I/O.
        }
    }

    private fun BluetoothServerSocket.closeQuietly() {
        try {
            close()
        } catch (_: IOException) {
            // Closing is best-effort; its purpose is to release a blocked accept().
        }
    }

    private data class SessionTiming(
        val acceptedAtMs: Long,
        val establishedAtMs: AtomicLong = AtomicLong(NOT_STARTED),
        val lastEstablishedFrameAtMs: AtomicLong = AtomicLong(NOT_STARTED),
        val writeStartedAtMs: AtomicLong = AtomicLong(NOT_STARTED),
        val closeRequested: AtomicBoolean = AtomicBoolean(false),
    )

    internal companion object {
        private const val TAG = "SppServerRuntime"
        private const val SERVICE_RECORD_NAME = "BTyPort Receiver"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        private const val SESSION_WATCHDOG_INTERVAL_MS = 250L
        private const val PREREQUISITE_CHECK_INTERVAL_MS = 500L
        private const val INITIAL_RETRY_DELAY_MS = 1_000L
        private const val MAX_RETRY_DELAY_MS = 5_000L
        private const val NOT_STARTED = 0L

        internal fun scheduleSocketClose(
            closeExecutor: ExecutorService,
            closeAction: () -> Unit,
        ) {
            try {
                closeExecutor.execute(closeAction)
            } catch (_: RejectedExecutionException) {
                closeAction()
            }
        }

        internal fun shouldSuppressListenerStatus(
            status: ReceiverConnectionStatus,
            hasActiveOrPendingPeer: Boolean,
        ): Boolean = hasActiveOrPendingPeer && (
            status == ReceiverConnectionStatus.LISTENING ||
                status == ReceiverConnectionStatus.ERROR
            )

        internal fun clearsDeferredListenerStatus(status: ReceiverConnectionStatus): Boolean =
            status == ReceiverConnectionStatus.NEEDS_BLUETOOTH ||
                status == ReceiverConnectionStatus.NEEDS_PERMISSION ||
                status == ReceiverConnectionStatus.NEEDS_INPUT_METHOD ||
                status == ReceiverConnectionStatus.NEEDS_PAIRED_DEVICE

        internal fun resolvePostSessionStatus(
            listenerReady: Boolean,
            lastListenerStatus: ReceiverConnectionStatus?,
        ): ReceiverConnectionStatus? = when {
            listenerReady -> ReceiverConnectionStatus.LISTENING
            lastListenerStatus == ReceiverConnectionStatus.ERROR -> ReceiverConnectionStatus.ERROR
            else -> null
        }
    }

    internal class StatusState {
        // Only a successful listener opening re-enables idle updates after a failure.
        var listenerReady = false
            private set
        var lastListenerStatus: ReceiverConnectionStatus? = null
            private set
        // Latched on prerequisite failure so concurrent session/listener updates cannot overwrite NEEDS_*.
        var prerequisiteFailed = false
            private set

        fun onListenerStatus(
            status: ReceiverConnectionStatus,
            hasActiveOrPendingPeer: Boolean,
        ): Boolean {
            if (prerequisiteFailed) return false
            listenerReady = status == ReceiverConnectionStatus.LISTENING
            if (status == ReceiverConnectionStatus.LISTENING || status == ReceiverConnectionStatus.ERROR) {
                lastListenerStatus = status
                return !shouldSuppressListenerStatus(status, hasActiveOrPendingPeer)
            }
            if (clearsDeferredListenerStatus(status)) {
                latchPrerequisiteFailure()
            }
            return true
        }

        fun onSessionStatus(status: ReceiverConnectionStatus): Boolean {
            if (prerequisiteFailed) return false
            if (clearsDeferredListenerStatus(status)) {
                latchPrerequisiteFailure()
            }
            return true
        }

        fun postSessionStatus(): ReceiverConnectionStatus? =
            if (prerequisiteFailed) null else resolvePostSessionStatus(listenerReady, lastListenerStatus)

        private fun latchPrerequisiteFailure() {
            listenerReady = false
            lastListenerStatus = null
            prerequisiteFailed = true
        }
    }
}
