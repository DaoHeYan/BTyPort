package io.github.daoheyan.btyport

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.daoheyan.btyport.connection.BluetoothController
import io.github.daoheyan.btyport.connection.ConnectionCommands
import io.github.daoheyan.btyport.connection.ConnectionManager
import io.github.daoheyan.btyport.spp.SppController
import io.github.daoheyan.btyport.spp.SppScope

/**
 * Process-level owner of Bluetooth runtime initialization, shutdown sequencing, and command
 * admission. [BluetoothService] acts only as the thin Android foreground-notification/idle shell.
 */
internal object BluetoothRuntime {
    internal interface ServiceHost {
        val stoppedByRuntime: Boolean
        fun onInputActivity()
        fun onRunningRequested(showForeground: Boolean): Boolean
        fun onRunningInitialized()
        fun onShutdownStarted()
        fun onShutdownCompleted()
    }

    private val WAITER_KEY = Any()
    private const val SHUTDOWN_TIMEOUT_MS = 2_000L

    internal val lifecycle = ProcessLifecycleStateMachine()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hostLock = Any()
    @Volatile private var activeHost: ServiceHost? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var markerOwner = 0L

    internal val commands: ConnectionCommands = ConnectionManager.createCommands(
        lifecycle = lifecycle,
        host = object : ConnectionCommands.Host {
            override fun onInputActivity() { activeHost?.onInputActivity() }
            override fun resume() { appContext?.let { requestRunning(it, showForeground = true) } }
            override fun shutdown() { appContext?.let { ctx -> mainHandler.post { beginShutdown(ctx) } } }
        },
    )

    internal fun attach(host: ServiceHost, context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        ConnectionManager.attachContext(ctx)
        synchronized(hostLock) { activeHost = host }
    }

    internal fun onServiceDestroyed(host: ServiceHost, context: Context) {
        appContext = context.applicationContext
        val wasActive = synchronized(hostLock) {
            if (activeHost === host) {
                activeHost = null
                true
            } else {
                false
            }
        }
        if (wasActive && !host.stoppedByRuntime) {
            lifecycle.cancelRestartIfClosing()
            beginShutdown(context)
        }
    }

    internal fun isRunning(): Boolean = lifecycle.isRunning()

    internal fun requestRunning(context: Context, showForeground: Boolean = false) {
        val ctx = context.applicationContext
        if (!BluetoothPermissions.hasConnectPermission(ctx)) return
        appContext = ctx
        ConnectionManager.attachContext(ctx)
        if (!lifecycle.requestRunning()) return
        if (activeHost?.onRunningRequested(showForeground) == false) {
            abortRestartToStopped(markerOwner)
            return
        }
        initializeRunningGeneration(ctx)
    }

    private fun initializeRunningGeneration(context: Context) {
        if (!lifecycle.isAcceptingCommands() || lifecycle.isRunning()) return
        lifecycle.runOrDefer(
            owner = WAITER_KEY,
            resume = { mainHandler.post { initializeRunningGeneration(context) } },
            initialize = {
                val generation = lifecycle.runningGeneration() ?: return@runOrDefer
                if (lifecycle.isRunning()) return@runOrDefer
                val pending = lifecycle.takePending()
                markerOwner = CrashMarker.recordRunningSession(context)
                ConnectionManager.attachContext(context)
                BluetoothController.init(context)
                if (pending.touchpadMode != null) {
                    BluetoothController.configureTouchpadMode(pending.touchpadMode)
                    BluetoothController.ensureHidDescriptor()
                }
                lifecycle.markInitialized(generation)
                if (pending.target != null) ConnectionManager.connect(pending.target)
                else if (pending.disableAutoPair) BluetoothController.disableAutoPair()
                activeHost?.onRunningInitialized()
            },
        )
    }

    internal fun onTaskRemoved(context: Context) {
        lifecycle.cancelRestartIfClosing()
        beginShutdown(context)
    }

    internal fun beginShutdown(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        when (val decision = lifecycle.beginShutdown(WAITER_KEY)) {
            ProcessLifecycleStateMachine.ShutdownDecision.Ignored -> return
            is ProcessLifecycleStateMachine.ShutdownDecision.StoppedBeforeInit -> {
                if (!lifecycle.isAcceptingCommands()) {
                    ConnectionManager.resetState()
                }
                activeHost?.onShutdownStarted()
                activeHost?.onShutdownCompleted()
            }
            is ProcessLifecycleStateMachine.ShutdownDecision.Closing -> {
                val closingMarkerOwner = markerOwner
                activeHost?.onShutdownStarted()
                // Mark the intent before detaching, so the detach projects Disconnecting rather than a
                // transient Idle. It also invalidates the durable connection snapshot; otherwise an
                // idle resume that reconnects the same MAC produces an equal Connected state, so
                // ConnectionManager never sees a new HID session and does not restart SPP.
                ConnectionManager.markDisconnecting(currentAddress = BluetoothController.currentHost()?.address)
                val hidResources = BluetoothController.prepareForShutdown()

                ShutdownSequence(
                    handler = mainHandler,
                    scope = SppScope.scope,
                    timeoutMs = SHUTDOWN_TIMEOUT_MS,
                    closeSpp = { onClosed -> SppController.disconnectWithResult(onClosed) },
                    cleanupHid = { BluetoothController.disconnectAndCleanup(hidResources) },
                    onFinished = { platformReleased ->
                        val action = lifecycle.finishShutdown(decision.closingGeneration, decision.cleanupToken)
                        if (action == ProcessLifecycleStateMachine.FinishAction.STALE) return@ShutdownSequence
                        val shouldRestart = action == ProcessLifecycleStateMachine.FinishAction.RESTART
                        CrashMarker.markOrderlyShutdown(ctx, closingMarkerOwner, platformReleased)
                        mainHandler.post {
                            if (shouldRestart && lifecycle.isAcceptingCommands()) {
                                val hasPermission = BluetoothPermissions.hasConnectPermission(ctx)
                                val foregroundReady = hasPermission &&
                                    (activeHost?.onRunningRequested(showForeground = true) != false)
                                if (foregroundReady) {
                                    ConnectionManager.resetState()
                                    initializeRunningGeneration(ctx)
                                } else {
                                    abortRestartToStopped(closingMarkerOwner)
                                }
                            } else {
                                // The ownership check and state reset share the main-thread initialization
                                // boundary; a new session cannot slip between them, and a restart that
                                // was canceled before initialization also resets ConnectionState to Idle.
                                if (CrashMarker.isCurrentSession(closingMarkerOwner) &&
                                    !lifecycle.isAcceptingCommands()
                                ) {
                                    ConnectionManager.resetState()
                                }
                                if (!shouldRestart && lifecycle.isStoppedAt(decision.closingGeneration)) {
                                    activeHost?.onShutdownCompleted()
                                }
                            }
                        }
                    },
                ).start()
            }
        }
    }

    private fun abortRestartToStopped(closingMarkerOwner: Long) {
        when (lifecycle.beginShutdown(WAITER_KEY)) {
            is ProcessLifecycleStateMachine.ShutdownDecision.StoppedBeforeInit -> {
                if (!lifecycle.isAcceptingCommands()) {
                    ConnectionManager.resetState()
                }
                activeHost?.onShutdownStarted()
                activeHost?.onShutdownCompleted()
            }
            ProcessLifecycleStateMachine.ShutdownDecision.Ignored,
            is ProcessLifecycleStateMachine.ShutdownDecision.Closing -> {
                if (CrashMarker.isCurrentSession(closingMarkerOwner) && !lifecycle.isAcceptingCommands()) {
                    ConnectionManager.resetState()
                }
            }
        }
    }
}
