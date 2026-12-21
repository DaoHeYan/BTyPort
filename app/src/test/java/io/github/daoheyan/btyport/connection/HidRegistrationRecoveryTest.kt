package io.github.daoheyan.btyport.connection

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class HidRegistrationRecoveryTest {
    /** Internal paths with no binder entry (re-register, radio pause) must still report the change. */
    @Test fun everyRegistrationChangeIsReportedIncludingInternalTransitions() {
        platform.observed = { recovery.isRegistered }
        recovery.ensureRegistration()
        recovery.appStatusChanged(true)
        assertEquals(listOf(true), platform.registrationChanges)
        recovery.appStatusChanged(true)
        assertEquals("Unchanged state is not reported again", listOf(true), platform.registrationChanges)

        recovery.proxyConnected() // REGISTERED → register(): registration dropped without a binder call
        assertEquals(listOf(true, false), platform.registrationChanges)
        recovery.appStatusChanged(true)
        platform.radioReady = false
        recovery.appStatusChanged(true) // pausedForRadio() drops the registration
        assertEquals(listOf(true, false, true, false), platform.registrationChanges)
    }

    @Test fun lateSuccessWhileRadioIsUnavailableCannotPublishReadiness() {
        platform.radioReady = false
        recovery.appStatusChanged(true)
        recovery.markRegistered()
        assertFalse(recovery.isRegistered)
        assertEquals(0, platform.ready)
        clock.advanceBy(30_000)
        assertEquals(0, platform.registrations)
    }
    @Test fun coldStartWaitsForRadioOnWithoutSpendingTheRecoveryBudget() {
        platform.radioReady = false
        platform.hasProxy = false
        recovery.ensureRegistration()
        clock.advanceBy(30_000)
        assertEquals(0, platform.proxyRequests)
        assertEquals(0, platform.registrations)
        assertEquals(0, platform.failed)
        platform.radioReady = true
        recovery.ensureRegistration()
        assertEquals(1, platform.proxyRequests)
        platform.hasProxy = true
        recovery.proxyConnected()
        recovery.appStatusChanged(true)
        assertTrue(recovery.isRegistered)
    }

    @Test fun earlyProxyCannotRegisterBeforeRadioOnAndOnDoesNotDoubleRegister() {
        platform.radioReady = false
        recovery.proxyConnected()
        assertEquals(0, platform.registrations)
        platform.radioReady = true
        recovery.ensureRegistration()
        recovery.proxyConnected()
        assertEquals(1, platform.registrations)
        recovery.appStatusChanged(true)
        assertTrue(recovery.isRegistered)
    }

    @Test fun profileLossDuringRadioShutdownDoesNotStartNewRecoveryWork() {
        recovery.proxyConnected()
        platform.radioReady = false
        platform.hasProxy = false
        recovery.proxyDisconnected()
        clock.advanceBy(30_000)
        assertEquals(0, platform.proxyRequests)
        assertEquals(1, platform.registrations)
        assertEquals(0, platform.failed)
        platform.radioReady = true
        recovery.ensureRegistration()
        assertEquals(1, platform.proxyRequests)
    }

    @Test fun profileLossCannotBypassAnUnregisterStillInFlight() {
        platform.immediateUnregister = false
        recovery.reregister()
        platform.hasProxy = false
        recovery.proxyDisconnected()
        clock.advanceBy(5_000)
        assertEquals(0, platform.proxyRequests)
        assertEquals(0, platform.registrations)
        platform.hasConfirmedRelease = false
        checkNotNull(platform.unregisterCallback)(false)
        clock.advanceBy(500)
        assertEquals(1, platform.proxyRequests)
    }

    @Test fun elapsedCompatibilityIntervalCannotReplaceUnregisterConfirmation() {
        platform.immediateUnregister = false
        recovery.markRegistered()
        recovery.reregister()
        clock.advanceBy(5_000)
        recovery.reregister()
        assertEquals(1, platform.unregistrations)
        assertEquals(0, platform.registrations)
        assertEquals(0, platform.closes)
        checkNotNull(platform.unregisterCallback)(true)
        clock.advanceBy(499)
        assertEquals(0, platform.registrations)
        clock.advanceBy(1)
        assertEquals(1, platform.registrations)
    }

    @Test fun unknownReleaseReacquiresProxyEvenWhenAutomaticPairingIsDisabled() {
        platform.hasConfirmedRelease = false
        platform.autoRecoveryEnabled = false
        recovery.reregister()
        assertEquals(1, platform.closes)
        clock.advanceBy(500)
        assertEquals(0, platform.registrations)
        assertEquals(1, platform.proxyRequests)
        platform.hasProxy = true
        recovery.proxyConnected()
        assertEquals(1, platform.registrations)
    }

    @Test fun oldUnregisterCompletionCannotScheduleWorkAfterShutdownOrForReplacement() {
        platform.immediateUnregister = false
        recovery.reregister()
        val old = checkNotNull(platform.unregisterCallback)
        recovery.cancel()
        recovery.reregister()
        val replacement = checkNotNull(platform.unregisterCallback)
        old(false)
        old(true)
        clock.advanceBy(5_000)
        assertEquals(0, platform.registrations)
        assertEquals(0, platform.closes)
        replacement(true)
        clock.advanceBy(500)
        assertEquals(1, platform.registrations)
    }

    @Test fun trueAfterFalseRevokesProxyReuseDuringCompatibilityWait() {
        recovery.reregister()
        clock.advanceBy(250)
        platform.hasConfirmedRelease = false
        clock.advanceBy(250)
        assertEquals(0, platform.registrations)
        assertEquals(1, platform.closes)
        clock.advanceBy(500)
        assertEquals(1, platform.proxyRequests)
    }

    private val clock = ManualClock()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val platform = FakePlatform()
    private val recovery = HidRegistrationRecovery(platform, scope, clock::wait)

    @After fun cleanup() {
        recovery.cancel()
        clock.advanceBy(100_000)
        scope.cancel()
    }

    @Test fun acceptedCommandWaitsForCallbackAndSuccessCancelsDeadline() {
        recovery.proxyConnected()
        assertFalse(recovery.isRegistered)
        clock.advanceBy(4_999)
        assertEquals(1, platform.registrations)
        recovery.appStatusChanged(true)
        assertTrue(recovery.isRegistered)
        assertEquals(1, platform.ready)
        clock.advanceBy(20_000)
        assertEquals(1, platform.registrations)
        assertEquals(0, platform.failed)
    }

    @Test fun duplicateReregisterDoesNotRepeatUnregisterOrExtendWaitAndReadsLatestDescriptor() {
        recovery.markRegistered()
        recovery.reregister()
        assertFalse(recovery.isRegistered)
        clock.advanceBy(200)
        platform.descriptor = "new"
        recovery.reregister()
        recovery.ensureRegistration()
        clock.advanceBy(299)
        assertEquals(0, platform.registrations)
        assertEquals(1, platform.unregistrations)
        clock.advanceBy(1)
        assertEquals(listOf("new"), platform.descriptors)
        assertEquals(1, platform.invalidations)
        assertEquals(1, clock.pendingCount)
    }

    @Test fun repeatedInitDoesNotDuplicatePendingRegistration() {
        recovery.ensureRegistration()
        recovery.ensureRegistration()
        recovery.proxyConnected()
        assertEquals(1, platform.registrations)
        assertEquals(1, clock.pendingCount)
    }

    @Test fun missingCallbacksStopAfterThreeAttempts() {
        recovery.proxyConnected()
        clock.advanceBy(15_000)
        assertEquals(3, platform.registrations)
        assertEquals(1, platform.failed)
        assertFalse(recovery.isRegistered)
        clock.advanceBy(60_000)
        assertEquals(3, platform.registrations)
        assertEquals(0, clock.pendingCount)
    }

    @Test fun rejectedCommandsRetryWithBoundedBudgetAndNeverPublishReady() {
        platform.registerAccepted = false
        recovery.proxyConnected()
        clock.advanceBy(15_000)
        assertEquals(3, platform.registrations)
        assertEquals(listOf("registerApp", "registerApp", "registerApp"), platform.rejected)
        assertEquals(1, platform.failed)
        assertEquals(0, platform.ready)
        assertFalse(recovery.isRegistered)
        platform.registerAccepted = true
        recovery.ensureRegistration()
        recovery.appStatusChanged(true)
        assertTrue(recovery.isRegistered)
    }

    @Test fun unconfirmedRegistrationIsUnregisteredBeforeEachRetry() {
        // Bluetooth just turned on: registerApp returns false yet the service keeps this uid.
        platform.registerAccepted = false
        platform.immediateUnregister = false
        recovery.proxyConnected()
        clock.advanceBy(5_000)
        assertEquals(1, platform.unregistrations)
        assertEquals(1, platform.registrations)
        recovery.ensureRegistration()
        recovery.proxyConnected()
        assertEquals(1, platform.registrations)
        checkNotNull(platform.unregisterCallback)(true)
        assertEquals(2, platform.registrations)
        platform.registerAccepted = true
        recovery.appStatusChanged(true)
        assertTrue(recovery.isRegistered)
        assertEquals(0, platform.failed)
    }

    @Test fun unconfirmedRetryReleaseMustNotRegisterAgainOnTheSameProxy() {
        platform.immediateUnregister = false
        recovery.proxyConnected()
        clock.advanceBy(5_000)
        platform.hasConfirmedRelease = false
        checkNotNull(platform.unregisterCallback)(false)
        assertEquals(1, platform.registrations)
        assertEquals(1, platform.closes)
        clock.advanceBy(500)
        assertEquals(1, platform.proxyRequests)
        platform.hasProxy = true
        recovery.proxyConnected()
        assertEquals(2, platform.registrations)
    }

    @Test fun profileLossDuringRetryReleaseMustWaitForTheOutstandingUnregister() {
        platform.immediateUnregister = false
        recovery.proxyConnected()
        clock.advanceBy(5_000)
        platform.hasProxy = false
        recovery.proxyDisconnected()
        clock.advanceBy(5_000)
        assertEquals(0, platform.proxyRequests)
        checkNotNull(platform.unregisterCallback)(false)
        clock.advanceBy(500)
        assertEquals(1, platform.proxyRequests)
    }

    @Test fun repeatedFalseCallbacksCannotResetRetryBudgetOrReplacePendingRescue() {
        recovery.proxyConnected()
        repeat(3) {
            recovery.appStatusChanged(false)
            clock.advanceBy(250)
            recovery.appStatusChanged(false)
            clock.advanceBy(250)
        }
        assertEquals(3, platform.registrations)
        assertEquals(1, platform.failed)
        recovery.appStatusChanged(false)
        clock.advanceBy(20_000)
        assertEquals(3, platform.registrations)
    }

    @Test fun dirtyTimeoutClosesOnceAndReacquiresAfterCompatibilityWaitWithoutResettingBudget() {
        platform.needsPlatformRecovery = true
        recovery.proxyConnected()
        clock.advanceBy(5_000)
        assertEquals(1, platform.closes)
        assertEquals(0, platform.proxyRequests)
        clock.advanceBy(499)
        assertEquals(0, platform.proxyRequests)
        clock.advanceBy(1)
        assertEquals(1, platform.proxyRequests)
        platform.hasProxy = true
        recovery.proxyConnected()
        clock.advanceBy(10_000)
        assertEquals(3, platform.registrations)
        assertEquals(1, platform.closes)
        assertEquals(1, platform.failed)
    }

    @Test fun rejectedRegistrationRetainsDirtyProxyRescueCadenceAndBudget() {
        platform.needsPlatformRecovery = true
        platform.registerAccepted = false
        recovery.proxyConnected()
        clock.advanceBy(4_999)
        assertEquals(0, platform.closes)
        clock.advanceBy(1)
        assertEquals(1, platform.closes)
        clock.advanceBy(500)
        assertEquals(1, platform.proxyRequests)
        platform.hasProxy = true
        recovery.proxyConnected()
        clock.advanceBy(10_000)
        assertEquals(3, platform.registrations)
        assertEquals(1, platform.closes)
        assertEquals(1, platform.failed)
    }

    @Test fun missingProxyCallbacksAreBounded() {
        platform.hasProxy = false
        recovery.proxyDisconnected()
        clock.advanceBy(15_000)
        assertEquals(3, platform.proxyRequests)
        assertEquals(0, platform.registrations)
        assertEquals(1, platform.failed)
    }

    @Test fun coldInitOwnsProxyDeadlineAndDuplicateInitCannotResetIt() {
        platform.hasProxy = false
        recovery.ensureRegistration()
        clock.advanceBy(4_999)
        recovery.ensureRegistration()
        assertEquals(1, platform.proxyRequests)
        assertEquals(1, clock.pendingCount)
        clock.advanceBy(10_001)
        assertEquals(3, platform.proxyRequests)
        assertEquals(1, platform.failed)
        recovery.ensureRegistration()
        assertEquals(4, platform.proxyRequests)
        platform.hasProxy = true
        recovery.proxyConnected()
        recovery.appStatusChanged(true)
        assertTrue(recovery.isRegistered)
        clock.advanceBy(20_000)
        assertEquals(4, platform.proxyRequests)
    }

    @Test fun rejectedProxyRequestsAreBounded() {
        platform.hasProxy = false
        platform.proxyAccepted = false
        recovery.proxyDisconnected()
        clock.advanceBy(1_000)
        assertEquals(3, platform.proxyRequests)
        assertEquals(listOf("getProfileProxy", "getProfileProxy", "getProfileProxy"), platform.rejected)
        assertEquals(1, platform.failed)
    }

    @Test fun shutdownCancelsReregisterRescueWatchdogAndProxyReacquire() {
        recovery.reregister()
        recovery.cancel()
        clock.advanceBy(10_000)
        assertEquals(0, platform.registrations)

        recovery.markRegistered()
        recovery.appStatusChanged(false)
        recovery.cancel()
        clock.advanceBy(10_000)
        assertEquals(0, platform.registrations)

        recovery.proxyConnected()
        recovery.cancel()
        clock.advanceBy(10_000)
        assertEquals(1, platform.registrations)
        assertEquals(0, platform.failed)

        platform.needsPlatformRecovery = true
        recovery.ensureRegistration()
        clock.advanceBy(5_000)
        recovery.cancel()
        clock.advanceBy(10_000)
        assertEquals(1, platform.closes)
        assertEquals(0, platform.proxyRequests)
    }

    @Test fun radioOffCancelsPendingDeadlineAndClearsReadiness() {
        recovery.markRegistered()
        recovery.reregister()
        recovery.markUnregistered()
        clock.advanceBy(20_000)
        assertFalse(recovery.isRegistered)
        assertEquals(0, platform.registrations)
        assertEquals(0, platform.failed)
    }

    @Test fun disabledAutoRecoveryStopsRescueButExplicitReregisterStillWorks() {
        recovery.markRegistered()
        recovery.appStatusChanged(false)
        platform.autoRecoveryEnabled = false
        clock.advanceBy(500)
        assertEquals(0, platform.registrations)
        recovery.reregister()
        clock.advanceBy(500)
        assertEquals(1, platform.registrations)
    }

    @Test fun appStatusFalseWhileAutoRecoveryDisabledResetsPhaseSoManualConnectCanRegister() {
        recovery.markRegistered()
        platform.autoRecoveryEnabled = false
        recovery.appStatusChanged(false)
        assertFalse(recovery.isRegistered)
        clock.advanceBy(20_000)
        assertEquals(0, platform.registrations)

        recovery.ensureRegistration()
        assertEquals(1, platform.registrations)
        recovery.appStatusChanged(true)
        assertTrue(recovery.isRegistered)
    }

    @Test fun appStatusFalseDuringRegisterCallbackWithAutoRecoveryDisabledResetsToIdle() {
        platform.autoRecoveryEnabled = false
        recovery.ensureRegistration()
        assertEquals(1, platform.registrations)
        recovery.appStatusChanged(false)
        assertFalse(recovery.isRegistered)
        clock.advanceBy(20_000)
        assertEquals("Disabled auto-recovery must not retry automatically", 1, platform.registrations)

        recovery.ensureRegistration()
        assertEquals(2, platform.registrations)
    }

    @Test fun appStatusFalseWithAutoRecoveryDisabledPreservesInFlightExplicitReregister() {
        platform.autoRecoveryEnabled = false
        platform.immediateUnregister = false
        recovery.markRegistered()
        recovery.reregister()
        recovery.appStatusChanged(false)
        checkNotNull(platform.unregisterCallback)(true)
        clock.advanceBy(500)
        assertEquals(1, platform.registrations)
    }

    @Test fun proxyDelayContinuesDuringExplicitReregisterWhenAutoRecoveryDisabled() {
        platform.needsPlatformRecovery = true
        platform.autoRecoveryEnabled = false
        recovery.reregister()
        clock.advanceBy(500)
        assertEquals(1, platform.registrations)
        clock.advanceBy(5_000)
        assertEquals(1, platform.closes)
        clock.advanceBy(500)
        assertEquals(1, platform.proxyRequests)
    }

    @Test fun synchronousProxyAndRegistrationCallbacksCannotBeOverwrittenByCommandReturn() {
        platform.onRequest = {
            platform.hasProxy = true
            recovery.proxyConnected()
        }
        platform.onRegister = { recovery.appStatusChanged(true) }
        recovery.proxyDisconnected()
        assertTrue(recovery.isRegistered)
        clock.advanceBy(20_000)
        assertEquals(1, platform.registrations)
        assertEquals(1, platform.proxyRequests)
        assertEquals(0, platform.failed)
    }

    @Test fun connectedConfirmationCancelsWatchdogWithoutLaunchingAnotherConnect() {
        recovery.proxyConnected()
        recovery.markRegistered()
        clock.advanceBy(20_000)
        assertTrue(recovery.isRegistered)
        assertEquals(0, platform.ready)
        assertEquals(1, platform.registrations)
    }

    @Test fun newProxyAfterGracefulCancelDoesNotInheritOldRegistrationReadiness() {
        recovery.markRegistered()
        recovery.cancel()
        recovery.proxyConnected()
        assertFalse(recovery.isRegistered)
        assertEquals(1, platform.registrations)
    }

    @Test fun alreadyResumedOldDeadlineCannotShortenNewReregisterAfterShutdown() {
        clock.ignoreCancellation = true
        recovery.reregister()
        clock.advanceBy(200)
        recovery.cancel()
        recovery.reregister()
        assertEquals(2, clock.pendingCount)
        clock.advanceBy(300)
        assertEquals(0, platform.registrations)
        assertEquals(0, platform.proxyRequests)
        clock.advanceBy(200)
        assertEquals(1, platform.registrations)
    }

    private class FakePlatform : HidRegistrationRecovery.Platform {
        override var radioReady = true
        override var hasProxy = true
        override var autoRecoveryEnabled = true
        override var needsPlatformRecovery = false
        var registerAccepted = true
        var proxyAccepted = true
        var registrations = 0
        var unregistrations = 0
        var invalidations = 0
        var proxyRequests = 0
        var closes = 0
        var ready = 0
        var failed = 0
        var descriptor = "old"
        val descriptors = mutableListOf<String>()
        val rejected = mutableListOf<String>()
        var onRegister: () -> Unit = {}
        var onRequest: () -> Unit = {}
        override fun invalidateCallbacks() { invalidations++ }
        override fun registerApp(): Boolean {
            registrations++
            descriptors += descriptor
            onRegister()
            return registerAccepted
        }
        override var hasConfirmedRelease = true
        var unregisterCallback: ((Boolean) -> Unit)? = null
        var immediateUnregister = true
        override fun unregisterApp(onComplete: (Boolean) -> Unit) {
            unregistrations++
            if (immediateUnregister) onComplete(hasConfirmedRelease) else unregisterCallback = onComplete
        }
        override fun closeProxy() { closes++; hasProxy = false }
        override fun closeProxyAfterUnregister() = closeProxy()
        override fun requestProxy(): Boolean { proxyRequests++; onRequest(); return proxyAccepted }
        override fun onRegistered() { ready++ }
        override fun onFailure() { failed++ }
        override fun onRejected(command: String) { rejected += command }
        val registrationChanges = mutableListOf<Boolean>()
        var observed: () -> Boolean = { false }
        override fun onRegistrationChanged() { registrationChanges += observed() }
    }

    /** Drives the real coroutine deadline without wall-clock sleeps or an Android mock. */
    private class ManualClock {
        private data class Waiter(val due: Long, val signal: CompletableDeferred<Unit>)
        private var now = 0L
        private val waiters = mutableListOf<Waiter>()
        var ignoreCancellation = false
        val pendingCount: Int get() = waiters.size
        suspend fun wait(ms: Long) {
            val entry = Waiter(now + ms, CompletableDeferred())
            waiters += entry
            try {
                if (ignoreCancellation) withContext(NonCancellable) { entry.signal.await() }
                else entry.signal.await()
            } finally { waiters.remove(entry) }
        }
        fun advanceBy(ms: Long) {
            val end = now + ms
            while (true) {
                val next = waiters.minByOrNull { it.due }?.takeIf { it.due <= end } ?: break
                now = next.due
                waiters.remove(next)
                next.signal.complete(Unit)
            }
            now = end
        }
    }
}
