package io.github.daoheyan.btyport.connection

/** Pure rules; the Controller serializes calls with its existing HID callback owner lock. */
internal class PtpRecoveryPolicy {
    companion object {
        const val FAILURE_LIMIT = 3
        const val SHORT_CONNECTION_MS = 5_000L
        const val STABLE_CONNECTION_MS = 8_000L
    }

    // Identity, rather than MAC equality, distinguishes successive connections to the same host.
    class StableTicket internal constructor(val address: String, internal val connectedAtMs: Long)
    data class Failure(val count: Int) { val shouldStop: Boolean get() = count >= FAILURE_LIMIT }

    private var disconnectStreak = 0
    private var aclStallStreak = 0
    private var connection: StableTicket? = null
    private var stableTicket: StableTicket? = null

    fun reset() {
        disconnectStreak = 0
        aclStallStreak = 0
        invalidateConnection()
    }

    fun invalidateConnection() {
        connection = null
        cancelStability()
    }

    fun cancelStability() { stableTicket = null }

    fun isConnected(address: String): Boolean = connection?.address == address

    fun connected(address: String, nowMs: Long): StableTicket {
        aclStallStreak = 0
        return StableTicket(address, nowMs).also { connection = it; stableTicket = it }
    }

    fun markStable(ticket: StableTicket, nowMs: Long): Boolean {
        if (ticket !== stableTicket || nowMs - ticket.connectedAtMs < STABLE_CONNECTION_MS) return false
        disconnectStreak = 0
        stableTicket = null
        return true
    }

    fun disconnected(nowMs: Long, wasCurrentHost: Boolean, enabled: Boolean, autoPair: Boolean): Failure? {
        cancelStability()
        if (!wasCurrentHost) return null // Failed pending attempts are not short-lived connections.
        val previous = connection
        connection = null
        val shortLived = previous != null && nowMs >= previous.connectedAtMs &&
            nowMs - previous.connectedAtMs < SHORT_CONNECTION_MS
        if (!shortLived) disconnectStreak = 0
        return if (enabled && autoPair && shortLived) Failure(++disconnectStreak) else null
    }

    fun aclStalled(enabled: Boolean, autoPair: Boolean): Failure? =
        if (enabled && autoPair) Failure(++aclStallStreak) else null
}
