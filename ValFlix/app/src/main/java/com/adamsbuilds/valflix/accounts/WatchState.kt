package com.adamsbuilds.valflix.accounts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.MediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What a card should show: a check mark when watched, otherwise a progress bar (0..1) if started. */
data class WatchMark(val watched: Boolean, val progress: Float?) {
    companion object { val NONE = WatchMark(false, null) }
}

/**
 * Watched / in-progress state from two places: ValFlix's own resume points and the watch provider's
 * history and paused playback (Trakt, Simkl, MDBList or PunchPlay; nothing extra when the provider is
 * ValFlix itself). Backed by Compose state so cards update by themselves.
 */
class WatchState(private val prefs: Prefs, private val providers: WatchProviders, private val tmdb: com.adamsbuilds.valflix.tmdb.Tmdb) {
    private var watchedMovies by mutableStateOf<Set<Int>>(emptySet())
    /** Every show with watched episodes on the provider (show id -> "season:episode"), for show check marks. */
    private var watchedShows by mutableStateOf<Map<Int, Set<String>>>(emptyMap())
    /** How many regular episodes each show has had air so far (from TMDb), looked up as cards appear. */
    private val aired = mutableStateMapOf<Int, Int>()
    private val airedAsked = java.util.Collections.synchronizedSet(HashSet<Int>())
    /** When each count was looked up: again after some hours, as a new season takes a show's check mark away. */
    private val airedAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private var playback by mutableStateOf<Map<String, Float>>(emptyMap())
    private val showEpisodes = mutableStateMapOf<Int, Set<String>>()
    private var lastRefresh = 0L
    /** The provider's activity stamp as of the last complete refresh (see [WatchTracker.activityStamp]). */
    private var lastStamp: String? = null
    /** Which provider the data above came from; switching providers starts afresh. */
    private var from = ""
    /** Each part's change stamp as of when it was last read (see [WatchTracker.partStamps]). */
    private var lastParts: Map<String, String>? = null

    private fun provider(): WatchTracker {
        val p = providers.current
        if (p.id != from) {
            from = p.id
            watchedMovies = emptySet(); playback = emptyMap(); showEpisodes.clear(); watchedShows = emptyMap(); lastRefresh = 0L
            lastStamp = null; lastParts = null
        }
        return p
    }

    private val refreshLock = Mutex()

    /** Told the provider and its watched shows after each look at them. */
    @Volatile var onShows: ((String, Map<Int, Set<String>>) -> Unit)? = null

    /** The current provider's shows with watched episodes (show id -> "season:episode"). */
    fun allWatchedShows(): Map<Int, Set<String>> = watchedShows

    /** An episode turned out to be out already: these shows' aired counts are looked up again. */
    fun recountAired(shows: Set<Int>) {
        shows.forEach { airedAsked.remove(it); aired.remove(it); airedAt.remove(it) }
        // Their watched episodes too, the next time each page opens: Trakt's answer depends on it.
        reload += shows
    }
    private val reload: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Pulls the provider's watched movies, paused playback and (where it can list them) every show
     * with watched episodes, at most every few minutes unless forced. It runs to the end even if the
     * screen that asked goes away (switching tabs used to cut the slow watched-shows list off), and it
     * only counts as done once every part is in: if one fails, the next screen tries again straight away.
     */
    /** [played]: something was just played (its kind): its part and resume points are read whatever the stamps say (they can lag). */
    suspend fun refresh(force: Boolean = false, played: com.adamsbuilds.valflix.tmdb.MediaType? = null) {
        val p = provider()
        if (p is LocalTracker) return
        withContext(NonCancellable) {
            refreshLock.withLock {
                if (!force && System.currentTimeMillis() - lastRefresh < 5 * 60_000L) return@withLock
                val started = System.currentTimeMillis()
                // Nothing watched or paused since the last full load: keep what's here (one small request).
                val stamp = attempt { p.activityStamp() }
                if (!force && stamp != null && stamp == lastStamp && lastRefresh > 0L && from == p.id) {
                    onShows?.invoke(p.id, watchedShows)
                    lastRefresh = System.currentTimeMillis()
                    AppLog.i("watch", "${p.name}: nothing new since the last check, watched lists kept (${System.currentTimeMillis() - started} ms)")
                    return@withLock
                }
                // Only the parts that changed since they were last read (after an episode: episodes and resume
                // points, not your whole movie history). Without stamps, or the first time, all of them.
                val parts = attempt { p.partStamps() }
                val prev = lastParts
                val justPlayed = when (played) {
                    null -> emptySet()
                    com.adamsbuilds.valflix.tmdb.MediaType.MOVIE -> setOf("playback", "movies")
                    else -> setOf("playback", "shows")
                }
                fun changed(part: String) = parts == null || prev == null || parts[part] != prev[part] || part in justPlayed
                val readMovies = changed("movies")
                val readProgress = changed("playback")
                val readShows = p.listsWatchedShows && changed("shows")
                val movies = if (readMovies) attempt { p.watchedMovieIds() } else watchedMovies
                val progress = if (readProgress) attempt { p.playbackProgress() } else playback
                val shows = if (readShows) attempt { p.watchedShows() } else if (p.listsWatchedShows) watchedShows else null
                if (from != p.id) return@withLock
                if (readMovies) movies?.let { watchedMovies = it }
                if (readProgress) progress?.let { playback = it }
                if (readShows) shows?.let { freshShows(it) }
                if (shows != null) onShows?.invoke(p.id, watchedShows)
                val complete = movies != null && progress != null && (shows != null || !p.listsWatchedShows)
                if (complete) { lastRefresh = System.currentTimeMillis(); lastStamp = stamp }
                // A part that couldn't be read keeps its old stamp, so it's read again next time.
                if (parts != null) lastParts = parts.mapValues { (k, v) ->
                    val failed = (k == "movies" && readMovies && movies == null) || (k == "playback" && readProgress && progress == null) ||
                        (k == "shows" && readShows && shows == null)
                    if (failed) prev?.get(k) ?: "" else v
                }
                val showsNote = when {
                    !p.listsWatchedShows -> "can't list watched shows"
                    shows == null -> "couldn't get watched shows"
                    else -> "${shows.size} shows with watched episodes"
                }
                val read = listOfNotNull("movies".takeIf { readMovies }, "resume points".takeIf { readProgress }, "shows".takeIf { readShows })
                AppLog.i("watch", "${p.name}: ${movies?.size ?: "couldn't get"} watched movies, " +
                    "${progress?.size ?: "couldn't get"} resume points, $showsNote " +
                    "(${System.currentTimeMillis() - started} ms, read: ${read.ifEmpty { listOf("nothing new") }.joinToString()}" +
                    "${if (complete) "" else ", will try again on the next screen"})")
            }
        }
    }

    @Volatile private var seenStamp: String? = null
    @Volatile private var seenFrom = ""
    /** The provider that couldn't be reached at the last look, if any. */
    @Volatile private var unreachableFrom = ""

    /**
     * True when the watch provider changed since the last look (or, before any, since your rows were last
     * loaded) and ValFlix hasn't loaded that change yet: an edit on its website or another device.
     */
    suspend fun changedElsewhere(): Boolean {
        val p = provider()
        if (p is LocalTracker) return false
        val stamp = attempt { p.activityStamp() } ?: run { unreachableFrom = p.id; return false }
        // It couldn't be reached last time (paused, offline) and now can: your rows were left empty or old.
        if (unreachableFrom == p.id) {
            unreachableFrom = ""
            seenStamp = stamp; seenFrom = p.id
            AppLog.i("watch", "${p.name}: reachable again, reloading your rows")
            return true
        }
        // No look yet: compare with what the last load of your rows saw.
        val known = seenStamp.takeIf { seenFrom == p.id } ?: lastStamp
        seenStamp = stamp; seenFrom = p.id
        if (known == null || known == stamp || stamp == lastStamp) return false
        AppLog.i("watch", "${p.name}: changed elsewhere, reloading your rows")
        return true
    }

    /**
     * Just the watched movies and resume points (a long-press change on a movie): its check mark
     * updates at once, without re-reading every show.
     */
    suspend fun refreshMovies() {
        val p = provider()
        if (p is LocalTracker) return
        withContext(NonCancellable) {
            refreshLock.withLock {
                val movies = attempt { p.watchedMovieIds() }
                val progress = attempt { p.playbackProgress() }
                if (from != p.id) return@withLock
                movies?.let { watchedMovies = it }
                progress?.let { playback = it }
            }
        }
    }

    /**
     * The whole watched-shows list was read again. A show's page keeps its episodes for the session, so any that
     * changed since (marked on the service's website, say) show at once, and the page asks again next time it
     * opens. (The card had its check mark while none of the page's episodes had theirs.)
     */
    private fun freshShows(shows: Map<Int, Set<String>>) {
        val before = watchedShows
        watchedShows = shows
        for (id in showEpisodes.keys.toList()) {
            val now = shows[id].orEmpty()
            if (now == before[id].orEmpty()) continue
            showEpisodes[id] = showEpisodes[id].orEmpty() + now
            reload += id
        }
    }

    /** Show id -> the episode waiting in Next Episode ("season:episode"). */
    private var waitingNext by mutableStateOf<Map<Int, String>>(emptyMap())

    /** Next Episode (or Continue Watching) just came in. */
    fun nextEpisodes(entries: List<RowEntry>) {
        waitingNext = entries.filter { it.type == MediaType.TV && it.progress == null && (it.season ?: 0) > 0 && it.episode != null }
            .associate { it.tmdbId to "${it.season}:${it.episode}" }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** What Recently Watched had that the check marks didn't, when that was last looked into. */
    private var lookedInto: Set<String> = emptySet()

    /**
     * A Recently Watched row just came in: when it has something the watched lists don't (it was marked elsewhere a
     * moment ago), they're read again now, instead of the card having no check mark for up to 5 minutes. Once for each such find.
     */
    fun recentlyWatched(entries: List<RowEntry>) {
        if (lastRefresh == 0L || provider() is LocalTracker) return
        val lists = provider().listsWatchedShows
        val missing = entries.mapNotNull { e ->
            when {
                e.type == MediaType.MOVIE -> "m:${e.tmdbId}".takeIf { e.tmdbId !in watchedMovies }
                !lists || e.season == null || e.episode == null || e.season == 0 -> null
                else -> "${e.season}:${e.episode}".takeIf { it !in watchedShows[e.tmdbId].orEmpty() }?.let { "e:${e.tmdbId}:$it" }
            }
        }.toSet()
        val new = missing - lookedInto
        if (new.isEmpty()) return
        lookedInto = missing
        AppLog.i("watch", "${new.size} in Recently Watched without a check mark yet (${new.first()}): reading the watched lists again")
        scope.launch {
            if (new.any { it.startsWith("m:") }) refreshMovies()
            if (new.any { it.startsWith("e:") }) refresh(force = true, played = MediaType.TV)
        }
    }

    /** One provider call; a failure is null (and logged), never a crash. */
    private suspend fun <T> attempt(call: suspend () -> T?): T? = try {
        call()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.w("watch", "provider call failed: ${e.message}")
        null
    }

    /** Loads which episodes of a show are watched on the provider. */
    suspend fun loadShow(tmdbId: Int, imdbId: String?, force: Boolean = false) {
        val p = provider()
        if (p is LocalTracker) return
        val again = reload.remove(tmdbId)
        if (!force && !again && showEpisodes.containsKey(tmdbId)) return
        p.showWatchedEpisodes(tmdbId, imdbId)?.let {
            if (from == p.id) {
                showEpisodes[tmdbId] = it
                // Fresher than the all-shows list: keeps the show's check mark right straight away.
                val now = it.filter { e -> !e.startsWith("0:") }.toSet()
                val differs = watchedShows[tmdbId].orEmpty() != now
                watchedShows = watchedShows + (tmdbId to now)
                // Something marked here just now: what's next in the show is worked out straight away.
                if (differs) onShows?.invoke(providers.current.id, watchedShows)
            }
        }
    }

    /**
     * A show's check mark: every episode aired so far (specials aside) is watched. A new episode
     * airing takes it away again. Shows started but not finished get nothing for now.
     * Nor does one with an episode waiting in Next Episode: TMDb's own count can be hours behind a new season.
     */
    fun show(tmdbId: Int): WatchMark {
        val watched = watchedShows[tmdbId] ?: return WatchMark.NONE
        if (waitingNext[tmdbId]?.let { it !in watched } == true) return WatchMark.NONE
        val total = aired[tmdbId] ?: return WatchMark.NONE
        return if (total > 0 && watched.size >= total) WatchMark(true, null) else WatchMark.NONE
    }

    /**
     * Whether the provider lists watched episodes of the show. Read from Compose, so a card asks again
     * for the aired count once the watched-shows list arrives (it's usually still loading when Home's
     * cards first appear).
     */
    fun hasWatchedEpisodes(tmdbId: Int): Boolean = tmdbId in watchedShows

    /** Aired episodes not watched yet, for a show that's started and not finished; null otherwise or until known. */
    fun episodesLeft(tmdbId: Int): Int? {
        val watched = watchedShows[tmdbId]?.count { !it.startsWith("0:") } ?: return null
        val total = aired[tmdbId] ?: return null
        if (watched == 0) return null
        return (total - watched).takeIf { it > 0 }
    }

    /**
     * Looks up how many episodes a show has had air, if it has watched episodes; again after 6 hours, for
     * ones that aired since. Uses TMDb's plain show record (no cast, pictures or trailers).
     */
    suspend fun ensureAired(tmdbId: Int) {
        if (tmdbId !in watchedShows) return
        val known = aired[tmdbId]
        if (known != null && System.currentTimeMillis() - (airedAt[tmdbId] ?: 0L) < 6 * 3_600_000L) return
        if (known != null) airedAsked.remove(tmdbId)
        if (!airedAsked.add(tmdbId)) return
        val total = try {
            tmdb.airedEpisodes(tmdbId, again = known != null)
        } catch (e: CancellationException) {
            airedAsked.remove(tmdbId); throw e
        } catch (e: Exception) { null }
        if (total == null) { airedAsked.remove(tmdbId); return }
        aired[tmdbId] = total
        airedAt[tmdbId] = System.currentTimeMillis()
        if (known == total) return
        val watched = watchedShows[tmdbId]?.size ?: 0
        if (total > 0 && watched >= total) AppLog.i("watch", "show $tmdbId fully watched ($watched of $total aired episodes): check mark")
    }

    /** Drop cached provider data after something was played, so it's re-read next time. */
    fun invalidate(showTmdbId: Int?) {
        lastRefresh = 0L
        lastStamp = null
        if (showTmdbId != null) showEpisodes.remove(showTmdbId)
    }

    /**
     * Every episode of a show that's watched, or null while it isn't known: nothing read from the provider yet, or it
     * couldn't be asked. Kept by ValFlix itself: the ones finished on this device.
     */
    suspend fun surelyWatched(showTmdbId: Int): Set<String>? {
        if (providers.showsLocalProgress) return prefs.allProgress()
            .filter { it.key.startsWith("e:$showTmdbId:") && it.durationMs > 0 && it.positionMs >= it.durationMs * 0.9 }
            .map { it.key.removePrefix("e:$showTmdbId:") }.toSet()
        showEpisodes[showTmdbId]?.let { return it }
        return attempt { provider().showWatchedEpisodes(showTmdbId, null) }
    }

    fun watchedEpisodes(showTmdbId: Int): Set<String> = showEpisodes[showTmdbId].orEmpty()

    /** In-progress episodes of a show on the provider: (season, episode) -> percent. */
    fun showProgress(showTmdbId: Int): Map<Pair<Int, Int>, Float> =
        (providers.spots.percents(providers.current.id) + playback).mapNotNull { (k, v) ->
            val p = k.split(":")
            if (p.size == 4 && p[0] == "e" && p[1] == showTmdbId.toString()) (p[2].toInt() to p[3].toInt()) to v else null
        }.toMap()

    /** Where you stopped, in percent: the provider's, or the one kept here because it wouldn't take it. */
    private fun paused(key: String): Float? = playback[key] ?: providers.spots.percent(providers.current.id, key)

    /** ValFlix's own saved position, only while ValFlix is the watch provider. */
    private fun local(key: String): WatchMark? {
        if (!providers.showsLocalProgress) return null
        val (pos, dur) = prefs.getProgress(key) ?: return null
        if (dur <= 0) return null
        val f = pos.toFloat() / dur
        return when {
            f >= 0.92f -> WatchMark(true, null)
            f >= 0.02f -> WatchMark(false, f)
            else -> null
        }
    }

    // A paused spot on the provider always comes through, even on something watched before (a
    // rewatch): it stays watched, and carries where you stopped so it can be resumed.
    fun movie(tmdbId: Int): WatchMark {
        local(prefs.progressKey(tmdbId, null, null))?.let { if (it.watched || tmdbId !in watchedMovies) return it }
        val watched = tmdbId in watchedMovies
        paused("m:$tmdbId")?.let { return WatchMark(watched, it / 100f) }
        if (watched) return WatchMark(true, null)
        return WatchMark.NONE
    }

    fun episode(showTmdbId: Int, season: Int, episode: Int): WatchMark {
        val loc = local(prefs.progressKey(showTmdbId, season, episode))
        if (loc?.watched == true) return loc
        val watched = "$season:$episode" in showEpisodes[showTmdbId].orEmpty()
        paused("e:$showTmdbId:$season:$episode")?.let { return WatchMark(watched, it / 100f) }
        if (watched) return WatchMark(true, null)
        return loc ?: WatchMark.NONE
    }
}

/**
 * Regular episodes aired so far: every season before the last-aired episode's season in full, plus
 * that season up to the episode. Without a last-aired episode (TMDb doesn't say), every listed one.
 */
fun airedCount(seasons: List<Pair<Int, Int>>, lastSeason: Int?, lastEpisode: Int?): Int {
    val regular = seasons.filter { it.first > 0 }
    if (lastSeason == null || lastEpisode == null || lastSeason <= 0) return regular.sumOf { it.second }
    return regular.filter { it.first < lastSeason }.sumOf { it.second } + lastEpisode
}
