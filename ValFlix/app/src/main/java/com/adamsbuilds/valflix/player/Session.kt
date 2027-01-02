package com.adamsbuilds.valflix.player

import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.accounts.NextUp
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.ScrapeResult
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.MediaType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * The scrape query for a movie or one episode of a show. Without an IMDb id ([imdbOverride] or
 * TMDb's) the id is blank, and only the scrapers that search by name are used.
 */
fun scrapeQueryFor(details: Details, episode: Episode?, imdbOverride: String? = null): ScrapeQuery {
    val imdb = imdbOverride ?: details.imdbId ?: ImdbLookup.known(details) ?: ""
    val item = details.item
    val year = item.year.take(4).toIntOrNull() ?: 0
    if (item.type == MediaType.MOVIE) {
        return ScrapeQuery(imdb, true, title = item.title, year = year, aliases = details.altTitles, names = details.allNames, isAnime = details.isAnime, tmdbId = item.id, originalLanguage = details.originalLanguage)
    }
    val s = episode?.season ?: 1
    val e = episode?.number ?: 1
    // Count from the very first episode (anime releases often number this way).
    val before = details.seasons.filter { it.number in 1 until s }.sumOf { it.episodeCount }
    return ScrapeQuery(
        imdb, false, s, e, title = item.title, year = year, aliases = details.altTitles, names = details.allNames,
        absoluteEpisode = if (s >= 1) before + e else null, isAnime = details.isAnime, tmdbId = item.id,
        originalLanguage = details.originalLanguage, episodeName = episode?.name.orEmpty(),
    )
}

/**
 * What's playing in the built-in player, so it can show the season's episodes, offer the next
 * one and look up its sources before the credits roll. The player hands the episode it wants
 * next back through [pending]; the sources screen picks it up and plays it.
 */
object PlaybackSession {
    @Volatile var details: Details? = null; private set
    @Volatile var episode: Episode? = null; private set
    @Volatile var next: Episode? = null; private set
    /** The episode the player asked for (Next episode / Episodes), waiting for the sources screen. */
    @Volatile var pending: Episode? = null
    /** Episodes started on their own in a row, with no button pressed ("Are you still watching?"). */
    @Volatile var inARow = 0
    /** The episode about to start was started on its own (so the count above carries on). */
    @Volatile var autoNext = false

    // The sources found for what's playing, so the player can switch to another (Sources button).
    @Volatile var sources: List<com.adamsbuilds.valflix.scrape.Source> = emptyList()
    @Volatile var query: ScrapeQuery? = null
    @Volatile var debridNames: Map<String, String> = emptyMap()
    /** The source playing now (its hash). */
    /** The playing row's Source.key (its hash, or hash@debrid for a row pinned to one debrid). */
    @Volatile var playingHash: String? = null
    /** Where the last played source for this title is remembered (Settings › Resume with the same source). */
    @Volatile var rememberKey: String? = null

    /** What's playing was started for you (Autoplay, the next episode), so if it stops working the next copy may be too. */
    @Volatile var auto: Boolean = false
    /** Autoplay has other copies to try, so one that needs the backup player or isn't in your language is passed over. */
    @Volatile var canPass: Boolean = false
    /** Where the last play got to, for the next copy picked. */
    @Volatile var spot: ResumeSpot? = null

    /** The player closed because you pressed Back (not a failure or another episode). */
    @Volatile var closedByBack: Boolean = false

    /** The player closed because you asked for the source list (OK on the loading page). */
    @Volatile var wantsList: Boolean = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var prefetchKey: String? = null
    private var prefetch: Deferred<ScrapeResult>? = null

    fun start(graph: AppGraph, details: Details, episode: Episode?) {
        val same = this.details?.item?.id == details.item.id && this.episode == episode
        this.details = details
        this.episode = episode
        if (same && next != null) return
        next = null
        if (details.item.type != MediaType.TV || episode == null) return
        scope.launch { next = runCatching { findNext(graph, details, episode) }.getOrNull() }
    }

    /** The next episode that has aired (the shared next-episode check), or null when you're caught up. */
    private suspend fun findNext(graph: AppGraph, d: Details, ep: Episode): Episode? =
        NextUp.nextAired(d, { n -> graph.tmdb.season(d.item.id, n) }, ep.season, ep.number)

    suspend fun episodes(graph: AppGraph, season: Int): List<Episode> {
        val d = details ?: return emptyList()
        return runCatching { graph.tmdb.season(d.item.id, season) }.getOrDefault(emptyList())
    }

    private fun key(q: ScrapeQuery) = "${q.imdbId.ifBlank { q.title }}:${q.season}:${q.episode}"

    /** Looks up the next episode's sources in the background so it starts straight away. */
    fun prefetchNext(graph: AppGraph) {
        val d = details ?: return
        val n = next ?: return
        val q = scrapeQueryFor(d, n)
        val k = key(q)
        synchronized(this) {
            if (prefetchKey == k) return
            prefetchKey = k
            prefetch = scope.async { graph.sources.find(q) }
        }
    }

    /** The prefetched sources for [q], if they were looked up (handed over once). */
    fun takePrefetched(q: ScrapeQuery): Deferred<ScrapeResult>? = synchronized(this) {
        if (prefetchKey != key(q)) return null
        val p = prefetch
        prefetch = null
        prefetchKey = null
        p
    }
}

/**
 * For titles TMDb has no IMDb id for yet (often brand-new ones): TMDb is asked again, then Trakt and
 * Simkl, which often have it first. What's found is kept for the session.
 */
object ImdbLookup {
    private val found = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun key(d: Details) = "${d.item.type}:${d.item.id}"

    fun known(d: Details): String? = found[key(d)]

    suspend fun find(graph: AppGraph, d: Details): String? {
        d.imdbId?.let { return it }
        known(d)?.let { return it }
        val movie = d.item.type == MediaType.MOVIE
        val id = runCatching { graph.tmdb.freshImdbId(d.item.type, d.item.id) }.getOrNull()
            ?: runCatching { graph.trakt.imdbFor(movie, d.item.id) }.getOrNull()
            ?: runCatching { graph.simkl.imdbFor(movie, d.item.id) }.getOrNull()
        if (id != null) {
            found[key(d)] = id
            com.adamsbuilds.valflix.core.AppLog.i("search", "IMDb id for ${d.item.title} found elsewhere: $id")
        } else {
            com.adamsbuilds.valflix.core.AppLog.w("search", "no IMDb id anywhere for ${d.item.title}: searching by name")
        }
        return id
    }
}
