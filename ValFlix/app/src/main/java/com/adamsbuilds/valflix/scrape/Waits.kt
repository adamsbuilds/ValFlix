package com.adamsbuilds.valflix.scrape

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay

/** Asking several services at once without the slowest deciding how long it takes. */
object Waits {
    /** Your clouds: whatever has answered by now is used, the rest is added to the list when it comes. */
    const val CLOUD_MS = 3_000L
    /** Cached checks: how long the others get once one service has found something. */
    const val CHECK_MS = 4_000L

    /**
     * Waits until all of [jobs] are done, or [graceMs] after the first that had something ([useful]), or [graceMs] from
     * the start when [fromStart]. [waiting] is told who's still being waited for, whenever that changes.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun <T> enough(jobs: Map<String, Deferred<T>>, graceMs: Long, fromStart: Boolean = false, waiting: (Set<String>) -> Unit = {}, useful: (T) -> Boolean): Map<String, T> {
        var since = if (fromStart) System.nanoTime() else 0L
        var told: Set<String>? = null
        while (true) {
            val done = jobs.filterValues { it.isCompleted }
            val left = jobs.keys - done.keys
            if (left != told) { told = left; waiting(left) }
            fun answers() = done.filterValues { it.getCompletionExceptionOrNull() == null }.mapValues { it.value.getCompleted() }
            if (left.isEmpty()) return answers()
            if (since == 0L && answers().values.any(useful)) since = System.nanoTime()
            if (since != 0L && (System.nanoTime() - since) / 1_000_000 >= graceMs) { waiting(emptySet()); return answers() }
            delay(25)
        }
    }

    /** "TorBox", "TorBox and Premiumize", "TorBox, Premiumize and 2 more". */
    fun names(list: List<String>): String = when {
        list.size <= 1 -> list.firstOrNull().orEmpty()
        list.size == 2 -> "${list[0]} and ${list[1]}"
        else -> "${list[0]}, ${list[1]} and ${list.size - 2} more"
    }
}
