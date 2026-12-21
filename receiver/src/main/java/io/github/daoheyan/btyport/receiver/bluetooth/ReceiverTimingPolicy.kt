package io.github.daoheyan.btyport.receiver.bluetooth

internal object ReceiverTimingPolicy {
    const val HELLO_TIMEOUT_MS = 5_000L
    const val WRITE_TIMEOUT_MS = 2_000L
    const val ESTABLISHED_IDLE_TIMEOUT_MS = 16_000L

    fun expiredDeadline(
        nowMs: Long,
        acceptedAtMs: Long,
        establishedAtMs: Long?,
        lastEstablishedFrameAtMs: Long?,
        writeStartedAtMs: Long?,
    ): ExpiredDeadline? = when {
        writeStartedAtMs != null && nowMs - writeStartedAtMs >= WRITE_TIMEOUT_MS ->
            ExpiredDeadline.WRITE

        establishedAtMs == null && nowMs - acceptedAtMs >= HELLO_TIMEOUT_MS ->
            ExpiredDeadline.HELLO

        establishedAtMs != null &&
            lastEstablishedFrameAtMs != null &&
            nowMs - lastEstablishedFrameAtMs > ESTABLISHED_IDLE_TIMEOUT_MS ->
            ExpiredDeadline.ESTABLISHED_IDLE

        else -> null
    }

    enum class ExpiredDeadline {
        HELLO,
        WRITE,
        ESTABLISHED_IDLE,
    }
}
