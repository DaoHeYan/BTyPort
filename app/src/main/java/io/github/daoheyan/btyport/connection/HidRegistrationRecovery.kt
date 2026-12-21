package io.github.daoheyan.btyport.connection

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One registration state, retry budget and cancellable coroutine deadline. */
internal class HidRegistrationRecovery(
    private val platform: Platform,
    private val scope: CoroutineScope,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    // Platform callbacks (onRegistered/onFailure) may emit listener effects; deliver them after the lock.
    private val effects: DeferredEffects? = null,
    // Shared with the HID SessionOwners: their state machines nest into this one and back.
    private val lock: Any = Any(),
) {
    interface Platform {
        val radioReady: Boolean
        val hasProxy: Boolean
        val autoRecoveryEnabled: Boolean
        val needsPlatformRecovery: Boolean
        fun invalidateCallbacks()
        fun registerApp(): Boolean
        fun unregisterApp(onComplete: (Boolean) -> Unit)
        val hasConfirmedRelease: Boolean
        fun closeProxy()
        fun closeProxyAfterUnregister()
        fun requestProxy(): Boolean
        fun onRegistered()
        fun onFailure()
        fun onRejected(command: String)
        /** [isRegistered] changed on any path (callbacks, deadlines, radio pause). */
        fun onRegistrationChanged() = Unit
    }

    internal enum class Phase {
        IDLE, REGISTERED, UNREGISTER_CALLBACK, REREGISTER_DELAY, REREGISTER_PROXY_DELAY, RESCUE_DELAY, REGISTER_REJECTED,
        REGISTER_CALLBACK, DISCARD_CALLBACK, PROXY_DELAY, PROXY_CALLBACK, PROXY_RETRY, FAILED,
    }

    // Shutdown can arrive from the bounded emergency worker. State transitions and
    // deadline ownership share [lock]; ordinary events/deadlines run on Main.
    private var phase = Phase.IDLE
    private var failures = 0
    private var deadlineOwner = 0L
    private var pending: Job? = null
    @Volatile var isRegistered = false
        private set(value) {
            if (field == value) return
            field = value
            platform.onRegistrationChanged()
        }

    private fun <T> gated(block: () -> T): T {
        val gate = effects ?: return block()
        return gate.guarded(block)
    }

    fun proxyConnected() = gated { synchronized(lock) {
        if (phase in setOf(Phase.REGISTER_CALLBACK, Phase.UNREGISTER_CALLBACK, Phase.REREGISTER_DELAY, Phase.REREGISTER_PROXY_DELAY,
                Phase.RESCUE_DELAY, Phase.REGISTER_REJECTED, Phase.DISCARD_CALLBACK)) return@synchronized
        if (phase != Phase.PROXY_CALLBACK && phase != Phase.PROXY_RETRY) failures = 0
        cancelDeadline()
        register()
    } }

    fun proxyDisconnected() = gated { synchronized(lock) {
        // A lost profile is not completion of an already issued unregister Binder call.
        if (phase in setOf(Phase.UNREGISTER_CALLBACK, Phase.DISCARD_CALLBACK, Phase.REREGISTER_DELAY, Phase.REREGISTER_PROXY_DELAY)) return@synchronized
        cancelDeadline()
        isRegistered = false
        failures = 0
        requestProxy()
    } }

    fun ensureRegistration() = gated { synchronized(lock) {
        if (phase != Phase.IDLE && phase != Phase.FAILED) return@synchronized
        failures = 0
        register()
    } }

    fun reregister() = gated { synchronized(lock) {
        if (pausedForRadio()) return@synchronized
        // Read the descriptor only when registering; repeated requests during this
        // interval must not repeat unregisterApp or extend the compatibility wait.
        if (phase in setOf(Phase.UNREGISTER_CALLBACK, Phase.REREGISTER_DELAY, Phase.REREGISTER_PROXY_DELAY)) return@synchronized
        cancelDeadline()
        failures = 0
        isRegistered = false
        phase = Phase.UNREGISTER_CALLBACK
        val owner = deadlineOwner
        platform.invalidateCallbacks()
        platform.unregisterApp { confirmed ->
            gated { synchronized(lock) {
                if (deadlineOwner != owner || phase != Phase.UNREGISTER_CALLBACK) return@synchronized
                if (confirmed) schedule(Phase.REREGISTER_DELAY, REREGISTER_INTERVAL_MS)
                else reacquireAfterUnknownRelease()
            } }
        }
    } }

    fun appStatusChanged(registered: Boolean) = gated { synchronized(lock) {
        if (pausedForRadio()) return@synchronized
        if (registered) {
            completeRegistration()
            platform.onRegistered()
        } else {
            isRegistered = false
            if (!platform.autoRecoveryEnabled) {
                when (phase) {
                    Phase.REGISTERED, Phase.REGISTER_CALLBACK, Phase.REGISTER_REJECTED, Phase.RESCUE_DELAY -> cancel()
                    else -> Unit
                }
                return@synchronized
            }
            when (phase) {
                Phase.REGISTER_CALLBACK, Phase.REGISTER_REJECTED -> retry(Phase.RESCUE_DELAY, RESCUE_INTERVAL_MS)
                Phase.REGISTERED, Phase.IDLE -> {
                    failures = 0
                    schedule(Phase.RESCUE_DELAY, RESCUE_INTERVAL_MS)
                }
                // A duplicate false cannot replace another deadline or reset its budget.
                else -> Unit
            }
        }
    } }

    /** CONNECTED also proves registration, without starting another auto-connect. */
    fun markRegistered() = gated { synchronized(lock) {
        if (!pausedForRadio()) completeRegistration()
    } }

    fun markUnregistered() = gated { synchronized(lock) {
        isRegistered = false
        cancel()
    } }

    /** Preserve confirmed registration when graceful shutdown keeps a live proxy. */
    fun cancel() = gated { synchronized(lock) {
        cancelDeadline()
        failures = 0
        phase = if (isRegistered) Phase.REGISTERED else Phase.IDLE
    } }

    private fun completeRegistration() {
        cancelDeadline()
        failures = 0
        isRegistered = true
        phase = Phase.REGISTERED
    }

    private fun register() {
        if (pausedForRadio()) return
        if (!platform.hasProxy) { requestProxy(); return }
        isRegistered = false
        schedule(Phase.REGISTER_CALLBACK, CALLBACK_TIMEOUT_MS)
        val owner = deadlineOwner
        if (!platform.registerApp() && deadlineOwner == owner && phase == Phase.REGISTER_CALLBACK) {
            platform.onRejected("registerApp")
            // Retain the OEM recovery cadence even when the API rejects the command:
            // first failure still gets the established proxy rescue after five seconds.
            schedule(Phase.REGISTER_REJECTED, CALLBACK_TIMEOUT_MS)
        }
    }

    private fun requestProxy() {
        if (pausedForRadio()) return
        schedule(Phase.PROXY_CALLBACK, CALLBACK_TIMEOUT_MS)
        val owner = deadlineOwner
        if (!platform.requestProxy() && deadlineOwner == owner && phase == Phase.PROXY_CALLBACK) {
            platform.onRejected("getProfileProxy")
            retry(Phase.PROXY_RETRY, COMMAND_RETRY_INTERVAL_MS)
        }
    }

    private fun retry(next: Phase, waitMs: Long) {
        failures++
        if (failures >= MAX_FAILURES) {
            cancelDeadline()
            phase = Phase.FAILED
            platform.onFailure()
        } else schedule(next, waitMs)
    }

    /**
     * The single radio gate. While the adapter is not ON this state machine issues no platform
     * command (registerApp, getProfileProxy, reregister's unregisterApp) and no success callback
     * may publish readiness. Radio OFF is expected unavailability, not a failure: it clears the
     * deadline and retry budget instead of spending them. Returns true when paused.
     */
    private fun pausedForRadio(): Boolean {
        if (platform.radioReady) return false
        cancelDeadline()
        isRegistered = false
        failures = 0
        phase = Phase.IDLE
        return true
    }

    private fun deadlineExpired(expired: Phase) {
        when (expired) {
            Phase.REREGISTER_DELAY -> if (platform.hasConfirmedRelease) register() else reacquireAfterUnknownRelease()
            Phase.REREGISTER_PROXY_DELAY -> if (platform.hasProxy) register() else requestProxy()
            Phase.RESCUE_DELAY -> if (platform.autoRecoveryEnabled) register() else cancel()
            Phase.PROXY_DELAY -> requestProxy()
            Phase.PROXY_RETRY -> requestProxy()
            Phase.REGISTER_CALLBACK, Phase.REGISTER_REJECTED, Phase.PROXY_CALLBACK -> {
                failures++
                if (failures >= MAX_FAILURES) {
                    phase = Phase.FAILED
                    platform.onFailure()
                } else if (expired == Phase.PROXY_CALLBACK) register()
                else discardUnconfirmedRegistration { retryAfterUnconfirmedRegistration() }
            }
            else -> Unit
        }
    }

    private fun retryAfterUnconfirmedRegistration() {
        if (failures == 1 && platform.needsPlatformRecovery && platform.hasProxy) {
            platform.closeProxy()
            schedule(Phase.PROXY_DELAY, PROXY_REACQUIRE_INTERVAL_MS)
        } else register()
    }

    /**
     * A false or unanswered registerApp can still leave the service holding this uid as the
     * registered app. Request release before retrying, within the existing budget.
     * An unconfirmed release must retire its captured proxy, just like explicit reregister;
     * closing/rebinding a Java proxy does not itself prove the native registration is gone.
     */
    private fun discardUnconfirmedRegistration(then: () -> Unit) {
        if (!platform.hasProxy) { then(); return }
        phase = Phase.DISCARD_CALLBACK
        val owner = deadlineOwner
        platform.invalidateCallbacks()
        platform.unregisterApp { confirmed ->
            gated { synchronized(lock) {
                if (deadlineOwner != owner || phase != Phase.DISCARD_CALLBACK) return@synchronized
                if (confirmed && platform.hasConfirmedRelease) then()
                else reacquireAfterUnknownRelease()
            } }
        }
    }

    private fun reacquireAfterUnknownRelease() {
        platform.onRejected("unregisterApp completion")
        platform.closeProxyAfterUnregister()
        schedule(Phase.REREGISTER_PROXY_DELAY, PROXY_REACQUIRE_INTERVAL_MS)
    }

    private fun cancelDeadline() {
        deadlineOwner++
        pending?.cancel()
        pending = null
    }

    private fun schedule(next: Phase, waitMs: Long) {
        cancelDeadline()
        phase = next
        val owner = deadlineOwner
        val job = scope.launch(start = CoroutineStart.LAZY) {
            wait(waitMs)
            gated { synchronized(lock) {
                // Guard even a deadline already resumed when shutdown replaces its owner.
                if (deadlineOwner != owner || phase != next) return@synchronized
                pending = null
                deadlineExpired(next)
            } }
        }
        pending = job
        job.start()
    }

    internal companion object {
        const val REREGISTER_INTERVAL_MS = 500L
        const val RESCUE_INTERVAL_MS = 500L
        const val PROXY_REACQUIRE_INTERVAL_MS = 500L
        const val COMMAND_RETRY_INTERVAL_MS = 500L
        const val CALLBACK_TIMEOUT_MS = 5_000L
        const val MAX_FAILURES = 3
    }
}
