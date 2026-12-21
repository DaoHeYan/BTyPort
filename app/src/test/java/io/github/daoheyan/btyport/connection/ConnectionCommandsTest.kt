package io.github.daoheyan.btyport.connection

import io.github.daoheyan.btyport.ProcessLifecycleStateMachine
import io.github.daoheyan.btyport.state.ConnectionEvent
import io.github.daoheyan.btyport.state.SppSessionId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ConnectionCommandsTest {
    @Test fun deferredSwitchRetainsTargetAndDescriptorWithoutTouchingSharedResources() = runBlocking {
        val lifecycle = ProcessLifecycleStateMachine().apply { requestRunning() }
        val commands = ConnectionCommands(lifecycle, FakeHost(), RecordingIntents(), { false })
        assertTrue(commands.switchTo("new", ptp = true, switching = true))
        assertEquals(ProcessLifecycleStateMachine.Pending("new", true, false), lifecycle.takePending())
        lifecycle.markInitialized()
        lifecycle.beginShutdown()
        assertFalse(commands.switchTo("stale", ptp = false, switching = true))
        assertEquals(ProcessLifecycleStateMachine.Pending(), lifecycle.takePending())
    }

    @Test fun deferredSelectionKeepsLatestTargetAndModeAndIsConsumedOnce() {
        val lifecycle = ProcessLifecycleStateMachine().apply { requestRunning() }
        val host = FakeHost()
        val events = mutableListOf<ConnectionEvent>()
        val commands = ConnectionCommands(lifecycle, host, RecordingIntents(events), { false })
        assertTrue(commands.connect("old"))
        assertTrue(commands.configureTouchpadMode(true))
        assertTrue(commands.connect("new"))
        assertFalse(commands.configureTouchpadMode(true))
        assertEquals(ProcessLifecycleStateMachine.Pending("new", true, false), lifecycle.takePending())
        assertEquals(ProcessLifecycleStateMachine.Pending(null, null, false), lifecycle.takePending())
        assertEquals(listOf(ConnectionEvent.ConnectRequested("old", false),
            ConnectionEvent.ConnectRequested("new", false)), events)
        assertEquals(0, host.inputs)
    }

    @Test fun deferredDisconnectOnlyChangesLocalIntentAndLaterConnectReenablesAutoPair() {
        val lifecycle = ProcessLifecycleStateMachine().apply { requestRunning() }
        val events = mutableListOf<ConnectionEvent>()
        val commands = ConnectionCommands(lifecycle, FakeHost(), RecordingIntents(events), { false })
        var completed: Boolean? = null
        commands.disconnectInOrder(true) { completed = it }
        assertEquals(true, completed)
        assertEquals(ConnectionEvent.HidDisconnected, events.single())
        assertEquals(ProcessLifecycleStateMachine.Pending(null, null, true), lifecycle.takePending())
        commands.disconnectInOrder(true, "next") { assertTrue(it) }
        commands.connect("latest")
        assertEquals(ProcessLifecycleStateMachine.Pending("latest", null, false), lifecycle.takePending())
    }

    @Test fun closingLifecycleRejectsSelectionAndDoesNotPublishStateOrReplacePendingIntent() {
        val lifecycle = ProcessLifecycleStateMachine().apply { requestRunning() }
        val events = mutableListOf<ConnectionEvent>()
        val commands = ConnectionCommands(lifecycle, FakeHost(), RecordingIntents(events), { false })
        assertTrue(commands.connect("accepted"))
        lifecycle.markInitialized()
        lifecycle.beginShutdown()
        assertFalse(commands.connect("stale"))
        assertFalse(commands.configureTouchpadMode(true))
        var calls = 0
        commands.disconnectInOrder(true, "stale") { assertFalse(it); calls++ }
        assertEquals(1, calls)
        assertEquals(1, events.size)
        assertEquals(ProcessLifecycleStateMachine.Pending("accepted", null, false), lifecycle.takePending())
    }

    @Test fun uninitializedRuntimeRejectsInputAndCannotDisconnectSharedTransports() = runBlocking {
        val lifecycle = ProcessLifecycleStateMachine().apply { requestRunning() }
        val host = FakeHost()
        val commands = ConnectionCommands(lifecycle, host, RecordingIntents(), { false })
        assertNull(commands.captureHidDestination())
        assertNull(commands.captureDestination(SppNeed.TOUCH)?.second)
        assertFalse(commands.sendHidReport(1, byteArrayOf()))
        assertFalse(commands.sendHidReportTo(HidDestination("new", 2), 1, byteArrayOf()))
        assertFalse(commands.sppSendTouch(SppSessionId("new", 2), byteArrayOf()))
        assertFalse(commands.sppSendMediaKey("play_pause"))
        assertEquals(io.github.daoheyan.btyport.spp.SppDeliveryResult.FAILED, commands.sppSendText("text", HidDestination("new", 2L)))
        commands.sppDisconnect(userInitiated = true)
        commands.sppConnect()
        commands.reRegisterHidApp()
        assertEquals(0, host.inputs)
    }

    @Test fun commandsForwardResumeAndShutdownEvenWhileClosingOrStopped() {
        val lifecycle = ProcessLifecycleStateMachine()
        val host = FakeHost()
        val commands = ConnectionCommands(lifecycle, host, RecordingIntents(), { false })
        commands.resumeService()
        lifecycle.requestRunning()
        lifecycle.markInitialized()
        lifecycle.beginShutdown()
        commands.resumeService()
        commands.shutdownConnection()
        assertEquals(2, host.resumes)
        assertEquals(1, host.shutdowns)
    }

    @Test fun independentStateMachinesRetainSeparateDeferredIntents() {
        val oldLifecycle = ProcessLifecycleStateMachine().apply { requestRunning() }
        val replacementLifecycle = ProcessLifecycleStateMachine().apply { requestRunning() }
        val old = ConnectionCommands(oldLifecycle, FakeHost(), RecordingIntents(), { false })
        val replacement = ConnectionCommands(replacementLifecycle, FakeHost(), RecordingIntents(), { false })
        old.connect("old")
        old.configureTouchpadMode(true)
        replacement.connect("new")
        assertEquals(ProcessLifecycleStateMachine.Pending("old", true, false), oldLifecycle.takePending())
        assertEquals(ProcessLifecycleStateMachine.Pending("new", null, false), replacementLifecycle.takePending())
    }

    /** Records deferred intents as the events ConnectionManager reduces them to. */
    private class RecordingIntents(
        private val events: MutableList<ConnectionEvent> = mutableListOf(),
    ) : ConnectionIntents {
        override fun connectPending(address: String) {
            events += ConnectionEvent.ConnectRequested(address, hardwareReady = false)
        }
        override fun disconnected(nextTargetAddress: String?) {
            events += if (nextTargetAddress == null) ConnectionEvent.HidDisconnected
                else ConnectionEvent.ConnectRequested(nextTargetAddress, hardwareReady = false)
        }
    }

    private class FakeHost : ConnectionCommands.Host {
        var inputs = 0
        var resumes = 0
        var shutdowns = 0
        override fun onInputActivity() { inputs++ }
        override fun resume() { resumes++ }
        override fun shutdown() { shutdowns++ }
    }
}
