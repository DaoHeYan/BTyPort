package io.github.daoheyan.btyport.spp

import android.bluetooth.BluetoothSocket
import io.github.daoheyan.btyport.protocol.SppCapabilities
import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.state.SppSessionId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * One transport's resources and child jobs. All mutable fields remain protected by
 * SppController's connectLock; extraction adds no new lock or independent state owner.
 * Cancel retracts queued work; the controller still owns blocking socket close/barriers.
 */
internal class SppSession(
    val id: SppSessionId,
    parentScope: CoroutineScope,
    onOutboxOverflow: () -> Unit,
    onOutboundProgress: () -> Unit = {},
) {
    val lifetime = SupervisorJob(parentScope.coroutineContext[Job])
    val scope = CoroutineScope(parentScope.coroutineContext + lifetime)
    val outbox = SppOutbox(onOverflow = onOutboxOverflow, onOutboundProgress = onOutboundProgress)
    var socket: BluetoothSocket? = null
    var socketConnected = false
    var capabilities: SppCapabilities? = null
    // Old four-byte WELCOME keeps the local payload limit.
    var peerMaxRecvBytes = SppFrame.MAX_PAYLOAD_SIZE
    val ready: Boolean get() = capabilities != null
    // Guarded by SppController's connectLock. Only inbound frames prove peer liveness;
    // outbound flushes only grant bounded grace while slow writes are still draining.
    var pongReceived = true
    var outboundProgressed = false
    var pointerFallbackUntilMs = 0L
    // The text/edit-key command deadline owns slow injection; never replay a missed result.
    var textInFlight = false
    var connectionJob: Job? = null
    var readerJob: Job? = null
    var writerJob: Job? = null
    var heartbeatJob: Job? = null
    var handshakeJob: Job? = null

    fun markInboundProgress() {
        pongReceived = true
    }

    fun markOutboundProgress() {
        outboundProgressed = true
    }

    fun cancel() {
        lifetime.cancel()
        outbox.close()
    }
}
