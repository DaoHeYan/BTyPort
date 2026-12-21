package io.github.daoheyan.btyport.connection

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * ACL readiness, state polling, a stuck-state deadline and reconnect backoff can coexist.
 * Keep one deadline coroutine for their earliest due work, rather than four independently
 * cancelled Runnables. Each work item transitions WAITING -> RUNNING -> removed/replaced.
 * Its ticket stays valid while a platform query runs outside the shared owner lock; cancel
 * or replacement invalidates that ticket before the query result can be published.
 * Production uses non-immediate Main dispatch so an already-due action is still queued.
 */
internal class HidReconnectSchedule(
    private val scope: CoroutineScope,
    private val owners: SessionOwner,
    private val nowMs: () -> Long,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    enum class Work { ACL_READY, HID_POLL, STATE_WATCHDOG, AUTO_RECONNECT }
    class Ticket internal constructor(internal val work: Work)
    private class Entry(
        val ticket: Ticket,
        val dueMs: Long,
        val action: (Ticket) -> Unit,
        var running: Boolean = false,
    )

    private val entries = mutableMapOf<Work, Entry>()
    private var deadline: Job? = null
    private var deadlineOwner = 0L

    fun schedule(work: Work, delayMs: Long, action: (Ticket) -> Unit) = owners.runCurrent {
        require(delayMs >= 0)
        entries[work] = Entry(Ticket(work), nowMs() + delayMs, action)
        armDeadline()
    }

    fun cancel(vararg work: Work) = owners.runCurrent {
        work.forEach { entries.remove(it) }
        armDeadline()
    }

    fun cancelAll() = owners.runCurrent {
        entries.clear()
        armDeadline()
    }

    fun isCurrent(ticket: Ticket): Boolean = owners.runCurrent {
        entries[ticket.work]?.ticket === ticket
    }

    /** Uses the same lock as session invalidation and controller result publication. */
    fun runIfCurrent(ticket: Ticket, action: () -> Unit): Boolean = owners.runCurrent {
        if (entries[ticket.work]?.ticket !== ticket) false
        else { action(); true }
    }

    private fun armDeadline() {
        val owner = ++deadlineOwner
        deadline?.cancel()
        deadline = null
        val next = entries.values.filterNot { it.running }.minByOrNull { it.dueMs } ?: return
        // Publish before starting; test dispatchers may resume inline.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // Main may have been busy before dispatch. Count that time toward the
            // original deadline, as Handler.postDelayed did; do not wait it twice.
            wait((next.dueMs - nowMs()).coerceAtLeast(0))
            fire(owner)
        }
        deadline = job
        job.start()
    }

    private fun fire(owner: Long) {
        val entry = owners.runCurrent {
            if (deadlineOwner != owner) return@runCurrent null
            deadline = null
            entries.values.filterNot { it.running }
                .minByOrNull { it.dueMs }?.takeIf { it.dueMs <= nowMs() }
                ?.also { it.running = true }
        } ?: return
        try {
            if (isCurrent(entry.ticket)) entry.action(entry.ticket)
        } finally {
            owners.runCurrent {
                // A callback can reentrantly replace itself or cancel another due item.
                if (entries[entry.ticket.work] === entry) entries.remove(entry.ticket.work)
                armDeadline()
            }
        }
    }
}
