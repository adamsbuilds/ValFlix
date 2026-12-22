package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.MediaType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Dropped shows and movies: kept out of Continue Watching, Next Episode and Movies in Progress.
 *
 * Drop (card menu on those rows) marks it dropped on the watch provider where it has a drop for that
 * kind (Trakt and MDBList: shows; Simkl: shows; WeTrakr and PunchPlay: shows and movies), and is always
 * noted here too, so the rows change at once and ValFlix knows to un-drop it. Where the service has no
 * drop, this note is the drop. Drops made on the service's own site or another app count as well
 * ([WatchTracker.droppedKeys]).
 *
 * Playing it again un-drops it: any new progress or a finished episode, here or on the service (a
 * service row entry newer than the drop). Un-drop on the title page does the same by hand.
 */
class Drops(private val prefs: Prefs) {

    private val lock = Any()

    /** "m:<tmdb>" / "t:<tmdb>" -> when it was dropped here (ms). */
    private fun local(): MutableMap<String, Long> = prefs.str(KEY).split('\n').mapNotNull { line ->
        val (k, at) = line.split('@').takeIf { it.size == 2 } ?: return@mapNotNull null
        k to (at.toLongOrNull() ?: return@mapNotNull null)
    }.toMap(LinkedHashMap())

    private fun save(m: Map<String, Long>) = prefs.set(KEY, m.entries.joinToString("\n") { "${it.key}@${it.value}" })

    fun key(type: MediaType, tmdbId: Int) = (if (type == MediaType.MOVIE) "m:" else "t:") + tmdbId

    /** Dropped here (by ValFlix), and when. */
    fun droppedAt(type: MediaType, tmdbId: Int): Long? = synchronized(lock) { local()[key(type, tmdbId)] }

    /** Dropped here or on [tracker]. */
    suspend fun isDropped(tracker: WatchTracker, type: MediaType, tmdbId: Int): Boolean {
        val k = key(type, tmdbId)
        if (synchronized(lock) { k in local() }) return true
        return runCatching { tracker.droppedKeys() }.getOrNull()?.contains(k) == true
    }

    /**
     * Drops it on [tracker] where it can, and notes it here either way. Returns how it went, for the toast:
     * true = on the service too, false = the service refused (kept here only), null = no drop there.
     */
    suspend fun drop(tracker: WatchTracker, type: MediaType, tmdbId: Int): Boolean? {
        synchronized(lock) { save(local().apply { put(key(type, tmdbId), System.currentTimeMillis()) }) }
        // Finished even when the menu that asked closes first (the row reloading under it did that, and the
        // cancelled request was then reported as "didn't take it" though PunchPlay had answered).
        return withContext(NonCancellable) {
            val sent = send(tracker, type, tmdbId, true)
            AppLog.i("drop", "dropped ${key(type, tmdbId)}" + when (sent) {
                true -> " on ${tracker.name}"
                false -> ": ${tracker.name} didn't take it, kept on this device"
                null -> ": ${tracker.name} has no drop for this, kept on this device"
            })
            sent
        }
    }

    private suspend fun send(tracker: WatchTracker, type: MediaType, tmdbId: Int, dropped: Boolean): Boolean? =
        try { tracker.setDropped(type, tmdbId, dropped) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            AppLog.w("drop", "${if (dropped) "drop" else "un-drop"} ${key(type, tmdbId)} on ${tracker.name}: ${e.javaClass.simpleName} ${e.message.orEmpty().take(120)}")
            false
        }

    /** Un-drops it here and on [tracker] (when it was dropped there, or [onService] says so). */
    suspend fun undrop(tracker: WatchTracker, type: MediaType, tmdbId: Int, why: String) {
        val k = key(type, tmdbId)
        val wasHere = synchronized(lock) { local().let { m -> (m.remove(k) != null).also { if (it) save(m) } } }
        val onService = runCatching { tracker.droppedKeys() }.getOrNull()?.contains(k) == true
        if (!wasHere && !onService) return
        withContext(NonCancellable) {
            val sent = send(tracker, type, tmdbId, false)
            AppLog.i("drop", "un-dropped $k ($why)" + when (sent) {
                true -> " on ${tracker.name}"
                false -> ": ${tracker.name} didn't take it"
                null -> ""
            })
        }
    }

    /**
     * A row without what's dropped. A title whose newest entry is later than when it was dropped here
     * (watched again elsewhere) comes back, and its drop is cleared the next time it's played here.
     */
    suspend fun filter(tracker: WatchTracker, entries: List<RowEntry>): List<RowEntry> {
        val here = synchronized(lock) { local() }
        val there = runCatching { tracker.droppedKeys() }.getOrNull().orEmpty()
        if (here.isEmpty() && there.isEmpty()) return entries
        val newest = entries.groupBy { key(it.type, it.tmdbId) }.mapValues { (_, es) -> es.maxOf { it.at } }
        return entries.filter { e ->
            val k = key(e.type, e.tmdbId)
            val at = here[k]
            when {
                at != null -> (newest[k] ?: 0L) > at + 60_000L
                else -> k !in there
            }
        }
    }

    private companion object {
        const val KEY = "drops.local"
    }
}
