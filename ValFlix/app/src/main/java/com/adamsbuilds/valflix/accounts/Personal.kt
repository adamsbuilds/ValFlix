package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** The personal rows ValFlix knows how to show. Each linked account fills the ones it can. */
enum class RowKind {
    CONTINUE,
    MOVIES_IN_PROGRESS,
    MOVIES_RECENT,
    SHOWS_NEXT,
    SHOWS_RECENT,
    WATCHLIST_MOVIES,
    WATCHLIST_SHOWS,
    RECOMMENDED_MOVIES,
    RECOMMENDED_SHOWS,
    COLLECTION_MOVIES,
    COLLECTION_SHOWS,
}

/**
 * One title in a personal row. For shows, [season]/[episode] is the episode the card is about
 * (the next one to watch, or the last one watched); [progress] is 0..100 when part-watched.
 */
data class RowEntry(
    val type: MediaType,
    val tmdbId: Int,
    val season: Int? = null,
    val episode: Int? = null,
    val progress: Float? = null,
    /** When it was last touched (ms), for sorting rows by most recent. */
    val at: Long = 0L,
)

/**
 * Builds personal rows from the watch provider (ValFlix's own resume points when that's ValFlix itself),
 * so they work with any provider, or none. [loadFrom] gives one service's own rows (offered separately in Appearance › Rows).
 */
class PersonalRows(private val prefs: Prefs, private val tmdb: Tmdb, private val drops: Drops, private val spots: DeviceSpots,
    private val early: EarlyAir, private val airDates: AirDates, private val watched: () -> Map<Int, Set<String>>, private val provider: () -> WatchTracker) {

    suspend fun load(kind: RowKind): List<RowEntry> = coroutineScope {
        val p = provider()
        val fromProvider = async { rowOrRetry(p, kind) { p.row(kind) } }
        // ValFlix's own resume points only while it's the watch provider; otherwise the service's rows alone.
        val local = if (p is LocalTracker) runCatching { local(kind) }.getOrDefault(emptyList()) else emptyList()
        arrange(kind, fromProvider.await() + local, p)
    }

    /** The whole of a row from the watch provider, for scrolling past the first batch. */
    suspend fun loadAll(kind: RowKind): List<RowEntry> = coroutineScope {
        val p = provider()
        val fromProvider = async { rowOrRetry(p, kind) { p.rowAll(kind) } }
        val local = if (p is LocalTracker) runCatching { local(kind) }.getOrDefault(emptyList()) else emptyList()
        arrange(kind, fromProvider.await() + local, p)
    }

    /** The whole of one service's own row. */
    suspend fun loadAllFrom(tracker: WatchTracker, kind: RowKind): List<RowEntry> =
        arrange(kind, rowOrRetry(tracker, kind) { tracker.rowAll(kind) }, tracker)

    /** One service's own row, without ValFlix's resume points mixed in. */
    suspend fun loadFrom(tracker: WatchTracker, kind: RowKind): List<RowEntry> =
        arrange(kind, rowOrRetry(tracker, kind) { tracker.row(kind) }, tracker)

    /**
     * A row, tried a second time if the first try was cancelled by something else (a shared read begun by a
     * page that has since closed) while this page still wants it. Swallowed, that came back as an empty
     * row, and the page showed nothing. Other failures are logged, not hidden.
     */
    private suspend fun rowOrRetry(tracker: WatchTracker, kind: RowKind, read: suspend () -> List<RowEntry>?): List<RowEntry> {
        repeat(2) { attempt ->
            try {
                return read().orEmpty()
            } catch (e: kotlinx.coroutines.CancellationException) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (attempt == 1) com.adamsbuilds.valflix.core.AppLog.w("rows", "${tracker.javaClass.simpleName} $kind: read cancelled twice")
            } catch (e: Exception) {
                com.adamsbuilds.valflix.core.AppLog.w("rows", "${tracker.javaClass.simpleName} $kind: ${e.javaClass.simpleName} ${e.message.orEmpty().take(120)}")
                return emptyList()
            }
        }
        return emptyList()
    }

    /**
     * Continue Watching and Next Episode: a show's "next episode" card only once that episode has aired
     * (TMDb's air date). Caught up on a show whose next episode comes next week, it isn't offered until then,
     * whichever service said what's next (some name the coming episode before it's out). Part-watched
     * episodes always stay. If TMDb can't be asked, the card stays.
     */
    /** Next episodes that have aired, each placed by the newer of last watched and its air date. */
    private suspend fun airedOnly(kind: RowKind, all: List<RowEntry>): List<RowEntry> {
        if (kind != RowKind.CONTINUE && kind != RowKind.SHOWS_NEXT) return all
        val today = java.time.LocalDate.now().toString()
        val started = System.currentTimeMillis()
        val before = airDates.asked.get()
        return coroutineScope {
            all.map { e ->
                async {
                    if (e.type != MediaType.TV || e.progress != null || e.season == null || e.episode == null) return@async e
                    val date = airDates.of(e.tmdbId, e.season, e.episode)?.date
                    if (date.isNullOrBlank() || date > today) return@async null
                    // Placed by whichever is newer: when you last watched the show, or when this episode came out
                    // (a new season of a show you'd caught up on moves up on release day; anything you watch
                    // after that still goes in front of it).
                    val aired = runCatching { java.time.LocalDate.parse(date).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull()
                    if (aired != null && aired > e.at) e.copy(at = aired) else e
                }
            }.mapNotNull { it.await() }
        }.also {
            airDates.save()
            val took = System.currentTimeMillis() - started
            if (took >= 500) com.adamsbuilds.valflix.core.AppLog.i("rows", "air dates for ${all.size} in $took ms, ${airDates.asked.get() - before} seasons asked for")
        }
    }

    /** With the titles [tracker] wouldn't keep a spot for (kept on this device), unless it has one for them after all. */
    private fun withDeviceSpots(kind: RowKind, all: List<RowEntry>, tracker: WatchTracker): List<RowEntry> {
        if (tracker is LocalTracker) return all
        val mine = when (kind) {
            RowKind.CONTINUE -> spots.entries(tracker.id)
            RowKind.MOVIES_IN_PROGRESS -> spots.entries(tracker.id).filter { it.type == MediaType.MOVIE }
            RowKind.SHOWS_NEXT -> spots.entries(tracker.id).filter { it.type == MediaType.TV }
            else -> return all
        }
        if (mine.isEmpty()) return all
        val has = all.filter { it.progress != null }.map { listOf(it.type, it.tmdbId, it.season, it.episode) }.toSet()
        return all + mine.filter { listOf(it.type, it.tmdbId, it.season, it.episode) !in has }
    }

    /**
     * With your next episode in shows where it's out before its official date ([EarlyAir]): the service still
     * says you're caught up. Only for the watch provider's own rows, and not for shows it already lists or you hid.
     */
    private fun withEarly(kind: RowKind, all: List<RowEntry>, tracker: WatchTracker): List<RowEntry> {
        if ((kind != RowKind.CONTINUE && kind != RowKind.SHOWS_NEXT) || tracker is LocalTracker || tracker.id != provider().id) return all
        val add = early.ready(tracker.id, watched())
        if (add.isEmpty()) return all
        val has = all.filter { it.type == MediaType.TV }.map { it.tmdbId }.toSet() + tracker.hiddenShows()
        return all + add.filterKeys { it !in has }.map { (id, e) -> RowEntry(MediaType.TV, id, e.season, e.episode) }
    }

    private suspend fun arrange(kind: RowKind, fromService: List<RowEntry>, tracker: WatchTracker): List<RowEntry> {
        val all0 = withEarly(kind, withDeviceSpots(kind, fromService, tracker), tracker)
        // Continue Watching, Next Episode, Movies in Progress: without what you dropped.
        val undropped = if (kind == RowKind.CONTINUE || kind == RowKind.SHOWS_NEXT || kind == RowKind.MOVIES_IN_PROGRESS)
            drops.filter(tracker, all0) else all0
        val all = airedOnly(kind, undropped)
        return when (kind) {
            // Lists keep the account's order; everything else is newest first.
            RowKind.WATCHLIST_MOVIES, RowKind.WATCHLIST_SHOWS,
            RowKind.RECOMMENDED_MOVIES, RowKind.RECOMMENDED_SHOWS -> all.distinctBy { it.type to it.tmdbId }
            else -> newestPerTitle(all)
        }
    }

    /** One card per movie/show: the most recent entry, preferring one with a part-watched episode at equal times. */
    private fun newestPerTitle(all: List<RowEntry>): List<RowEntry> =
        all.sortedWith(compareByDescending<RowEntry> { it.at }.thenByDescending { it.progress ?: 0f })
            .distinctBy { it.type to it.tmdbId }

    private data class Local(val type: MediaType, val id: Int, val season: Int?, val episode: Int?, val fraction: Double, val at: Long)

    private fun localEntries(): List<Local> = prefs.allProgress().mapNotNull { e ->
        if (e.durationMs <= 0) return@mapNotNull null
        val p = e.key.split(":")
        val f = e.positionMs.toDouble() / e.durationMs
        when (p.getOrNull(0)) {
            "m" -> p.getOrNull(1)?.toIntOrNull()?.let { Local(MediaType.MOVIE, it, null, null, f, e.updated) }
            "e" -> {
                val id = p.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
                Local(MediaType.TV, id, p.getOrNull(2)?.toIntOrNull(), p.getOrNull(3)?.toIntOrNull(), f, e.updated)
            }
            else -> null
        }
    }

    private suspend fun local(kind: RowKind): List<RowEntry> {
        val all = localEntries()
        // Episodes out early: ValFlix's own next episodes use them once they're found.
        if (kind == RowKind.CONTINUE || kind == RowKind.SHOWS_NEXT) early.check(LocalTracker.ID,
            all.filter { it.type == MediaType.TV && it.fraction > 0.92 }.groupBy { it.id }.mapValues { (_, l) -> l.map { "${it.season}:${it.episode}" }.toSet() })
        fun started(l: Local) = l.fraction in 0.02..0.92
        fun done(l: Local) = l.fraction > 0.92
        fun entry(l: Local, progress: Boolean) =
            RowEntry(l.type, l.id, l.season, l.episode, if (progress) (l.fraction * 100).toFloat() else null, l.at)
        return when (kind) {
            RowKind.CONTINUE -> all.filter(::started).map { entry(it, true) } + localNext(all)
            RowKind.MOVIES_IN_PROGRESS -> all.filter { it.type == MediaType.MOVIE && started(it) }.map { entry(it, true) }
            RowKind.MOVIES_RECENT -> all.filter { it.type == MediaType.MOVIE && done(it) }.map { entry(it, false) }
            RowKind.SHOWS_RECENT -> all.filter { it.type == MediaType.TV && it.fraction >= 0.02 }.map { entry(it, false) }
            RowKind.SHOWS_NEXT -> all.filter { it.type == MediaType.TV && started(it) }.map { entry(it, true) } + localNext(all)
            else -> emptyList()
        }
    }

    /** After an episode finished in ValFlix: the one after it, once it has aired (the shared next-episode check). */
    private suspend fun localNext(all: List<Local>): List<RowEntry> = coroutineScope {
        all.filter { it.type == MediaType.TV && it.fraction > 0.92 && it.season != null && it.episode != null }
            .distinctBy { it.id }
            .take(15)
            .map { l ->
                async {
                    val s = l.season!!
                    val e = l.episode!!
                    val d = runCatching { tmdb.details(MediaType.TV, l.id) }.getOrNull() ?: return@async null
                    val next = runCatching { NextUp.nextAired(d, { n -> tmdb.season(l.id, n) }, s, e) }.getOrNull()
                    next?.let { RowEntry(MediaType.TV, l.id, it.season, it.number, null, l.at) }
                }
            }.mapNotNull { it.await() }
    }
}
