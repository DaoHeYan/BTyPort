package io.github.daoheyan.btyport.spp

/** The UI wait must outlast the service's longest delivery attempt. */
object SppTextDeadlines {
    /** Single-chunk text and edit keys; staged multi-chunk text uses [stagedMs]. */
    const val SHORT_COMMAND_MS = 30_000L
    const val STAGED_MS = 300_000L
    const val CLIENT_MS = STAGED_MS + 5_000L

    fun stagedMs(payloadBytes: Int): Long {
        val kb = (payloadBytes.coerceAtLeast(0).toLong() + 1_023L) / 1_024L
        return (30_000L + kb * 1_100L).coerceIn(90_000L, STAGED_MS)
    }
}
