package io.github.daoheyan.btyport.connection

import kotlinx.coroutines.CancellationException

/**
 * Runs captured platform operations, without Android handles or global controller state.
 * Boolean means local API acceptance only; callers must not treat it as platform release.
 */
internal fun attemptHidCleanup(
    operations: List<Pair<String, () -> Boolean>>,
    onPermissionFailure: (String, SecurityException) -> Unit,
): Boolean {
    var accepted = true
    var unexpected: Exception? = null
    for ((name, operation) in operations) {
        try {
            if (!operation()) accepted = false
        } catch (e: CancellationException) {
            unexpected?.let { if (it !== e) e.addSuppressed(it) }
            throw e
        } catch (e: SecurityException) {
            accepted = false
            onPermissionFailure(name, e)
        } catch (e: Exception) {
            // Keep attempting the remaining captured cleanup, then surface the bug.
            val first = unexpected
            if (first == null) unexpected = e
            else if (first !== e) first.addSuppressed(e)
        }
    }
    unexpected?.let { throw it }
    return accepted
}
