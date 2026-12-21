package io.github.daoheyan.btyport.state

/** Transport-owned progress. READY means RFCOMM and the WELCOME handshake completed. */
data class SppConnectionStatus(
    val address: String? = null,
    val phase: SppPhase = SppPhase.IDLE,
) {
    /** Project availability for a connected HID host without storing a second readiness flag. */
    fun forConnection(connection: ConnectionState): SppConnectionStatus =
        if (connection is ConnectionState.Connected && address == connection.address) this
        else SppConnectionStatus()
}

/** [INCOMPATIBLE] persists a version/baseline mismatch so a recreated UI can still explain it. */
enum class SppPhase { IDLE, CONNECTING, HANDSHAKING, READY, RETRYING, INCOMPATIBLE, FAILED }
