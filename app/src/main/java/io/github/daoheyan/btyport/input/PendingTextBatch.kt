package io.github.daoheyan.btyport.input

/** Only an unstarted FIFO entry can grow; taking it freezes both content and deadline. */
internal class PendingTextBatch(
    private val owner: Any,
    initial: String,
    private val acceptedAtMs: Long,
) {
    private val lock = Any()
    private val text = StringBuilder(initial)
    private var bytes = initial.toByteArray(Charsets.UTF_8).size
    private var taken = false

    fun append(expectedOwner: Any, suffix: String): Boolean = synchronized(lock) {
        val additional = suffix.toByteArray(Charsets.UTF_8).size
        if (taken || owner != expectedOwner || suffix.contains('\n') ||
            bytes + additional > MAX_BYTES) return false
        text.append(suffix)
        bytes += additional
        true
    }

    fun take(nowMs: Long): Pair<String, Long> = synchronized(lock) {
        check(!taken) { "A text batch cannot be replayed" }
        taken = true
        text.toString() to (MAX_AGE_MS - (nowMs - acceptedAtMs).coerceAtLeast(0)).coerceAtLeast(0)
    }

    companion object {
        // Bounds additional text retained behind a receipt; larger pastes retain their own path.
        const val MAX_BYTES = 8 * 1024
        const val MAX_AGE_MS = 30_000L
    }
}
