package io.github.daoheyan.btyport.connection

import kotlinx.coroutines.CancellationException

/** Local acceptance only. A rejected or throwing attempt must release its pending intent. */
internal fun attemptHidConnect(
    connect: () -> Boolean,
    rollback: () -> Unit,
    onPermissionFailure: (SecurityException) -> Unit,
): Boolean {
    var accepted = false
    var failure: Exception? = null
    try {
        accepted = try {
            connect()
        } catch (e: SecurityException) {
            onPermissionFailure(e)
            false
        }
        return accepted
    } catch (e: Exception) {
        // Includes cancellation: roll back, then preserve the original failure.
        failure = e
        throw e
    } finally {
        if (!accepted) {
            try {
                rollback()
            } catch (e: CancellationException) {
                val original = failure
                if (original is CancellationException) {
                    if (original !== e) original.addSuppressed(e)
                } else {
                    if (original != null) e.addSuppressed(original)
                    throw e
                }
            } catch (e: Exception) {
                val original = failure
                if (original == null) throw e
                if (original !== e) original.addSuppressed(e)
            }
        }
    }
}
