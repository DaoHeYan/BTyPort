package io.github.daoheyan.btyport.state

/** Identifies the session that produced a notice, including a departing/failed session. */
data class SppSessionId(val address: String, val generation: Long)

/** One-shot transport fact. UI owns wording; this is not another durable readiness state. */
data class SppStatusEvent(val session: SppSessionId, val reason: SppStatusReason) {
    val connected: Boolean get() = reason == SppStatusReason.CONNECTED
}

enum class SppStatusReason {
    CONNECTED,
    DISCONNECT_REQUESTED,
    HOST_SWITCH,
    CONNECT_FAILED,
    HANDSHAKE_TIMEOUT,
    READ_FAILED,
    WRITE_FAILED,
    OUTBOX_FULL,
    HEARTBEAT_TIMEOUT,
    /** The peer's protocol version or baseline capabilities are incompatible; no automatic retry. */
    INCOMPATIBLE_PEER,
    STAGED_CANCELLED,
    STAGED_UNCONFIRMED,
}
