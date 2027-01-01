package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.tmdb.MediaType

/**
 * A service that keeps watch history: ValFlix itself (this device), Trakt, Simkl, MDBList or PunchPlay.
 * Each one fills in what it supports; the rest keep their do-nothing defaults. One of them is the
 * watch provider (Settings › Accounts), which drives what's shown (check marks, resume points, Next Up,
 * personal rows); see [WatchProviders].
 */
/** A service you can rate titles on (Trakt, Simkl, MDBList): 1-10, or null to take a rating off. */
interface Rater {
    val name: String
    val linked: Boolean
    suspend fun rate(type: com.adamsbuilds.valflix.tmdb.MediaType, tmdbId: Int, rating: Int?): Boolean
}

/** The body Trakt-style sync/ratings endpoints take (Trakt, Simkl and MDBList share it). */
fun ratingBody(type: com.adamsbuilds.valflix.tmdb.MediaType, tmdbId: Int, rating: Int?): org.json.JSONObject {
    val o = org.json.JSONObject().put("ids", org.json.JSONObject().put("tmdb", tmdbId))
    if (rating != null) o.put("rating", rating)
    return org.json.JSONObject().put(if (type == com.adamsbuilds.valflix.tmdb.MediaType.MOVIE) "movies" else "shows", org.json.JSONArray().put(o))
}

interface WatchTracker {
    val id: String
    val name: String
    val linked: Boolean

    /** Movie, one episode, a whole season (no episode), or a whole show (no season). */
    suspend fun markWatched(type: MediaType, tmdbId: Int, season: Int? = null, episode: Int? = null): Boolean
    suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int? = null, episode: Int? = null): Boolean
    suspend fun clearPlayback(type: MediaType, tmdbId: Int, season: Int? = null, episode: Int? = null)

    /** Sent once when playback stops: [WatchEvent.progressPct] of 100 (or past the credits) means watched. True when it was taken. */
    suspend fun scrobble(event: WatchEvent): Boolean = true

    /** While playing (WeTrakr's Now Playing): started, resumed or jumped ([playing] true), or paused. */
    suspend fun playing(event: WatchEvent, playing: Boolean) {}

    /**
     * The next read asks the service what changed instead of going by how long ago it last asked (a sync
     * check wants what's there now, not what was there a few minutes ago).
     */
    fun freshen() {}

    /** Playback left before anything worth recording: a session [playing] opened is dropped. */
    suspend fun dropLive(event: WatchEvent) {}

    // ---- Drop (Continue Watching / Next Episode › Drop; see [Drops]) ----

    /** Drops ([dropped] true) or un-drops a show or movie on the service. True when taken; null when it has no drop for that kind. */
    suspend fun setDropped(type: MediaType, tmdbId: Int, dropped: Boolean): Boolean? = null

    /** Shows hidden on the service, as of its last read (never offered as something to continue). */
    fun hiddenShows(): Set<Int> = emptySet()

    /** What's dropped on the service, as "m:<tmdb>" / "t:<tmdb>" (null: no drops read from it). */
    suspend fun droppedKeys(): Set<String>? = null

    // ---- What's watched, for check marks and progress bars (null = couldn't tell) ----

    /** TMDb ids of every watched movie. */
    suspend fun watchedMovieIds(): Set<Int>? = null
    /** Resume points: "m:<tmdb>" or "e:<showTmdb>:<s>:<e>" -> percent watched. */
    suspend fun playbackProgress(): Map<String, Float>? = null
    /** Watched episodes of one show as "season:episode". */
    suspend fun showWatchedEpisodes(tmdbId: Int, imdbId: String?): Set<String>? = null

    /**
     * Every show with watched episodes, in one go: show TMDb id -> its watched "season:episode"
     * (specials left out). Null when the service can't list them all at once.
     */
    suspend fun watchedShows(): Map<Int, Set<String>>? = null
    /** When you last watched each show (TMDb id -> ms), from the same list; shows it has no time for are left out. */
    suspend fun lastWatched(): Map<Int, Long> = emptyMap()
    /** Whether [watchedShows] is filled in (so a missing answer means it failed, worth trying again). */
    val listsWatchedShows: Boolean get() = false
    /**
     * When each part of what's watched last changed ("movies", "playback", "shows"), so only the parts
     * that changed are read again (after playing an episode, not all your movies too). Null: read them all.
     */
    suspend fun partStamps(): Map<String, String>? = null

    // ---- Watchlist ----

    val hasWatchlist: Boolean get() = false
    suspend fun inWatchlist(type: MediaType, tmdbId: Int): Boolean? = null
    suspend fun addToWatchlist(type: MediaType, tmdbId: Int): Boolean = false
    suspend fun removeFromWatchlist(type: MediaType, tmdbId: Int): Boolean = false

    // ---- Personal rows ----

    /** One of the personal rows (Continue Watching, Next Episode, watchlists…), or null when it has nothing for it. */
    suspend fun row(kind: RowKind): List<RowEntry>? = null
    /** The whole of a personal row, for scrolling past what [row] gave (by default the same). */
    suspend fun rowAll(kind: RowKind): List<RowEntry>? = row(kind)
    /**
     * A stamp that changes whenever anything watched or paused changes on the service, so ValFlix can
     * skip reloading watched lists when nothing has (null: unknown, always reload).
     */
    suspend fun activityStamp(): String? = null
    /** The personal rows this service can fill (offered as its own rows in Appearance › Rows). */
    val rowKinds: Set<RowKind> get() = emptySet()

    // ---- Sync watch providers (Settings › Accounts): history and resume points copied between accounts ----

    /** Whether this service can take part (it reads its history with times and adds plays in bulk). */
    val canSync: Boolean get() = false

    /**
     * Everything watched, with when (null: couldn't read it). By default from the check-mark reads, times
     * unknown (0); services that keep the times give them.
     */
    suspend fun syncRead(): SyncData? {
        val movies = watchedMovieIds() ?: return null
        val shows = watchedShows() ?: return null
        val resume = playbackProgress().orEmpty()
        return SyncData(movies.associateWith { 0L }, shows.mapValues { (_, eps) -> eps.associateWith { 0L } }, resume.mapValues { it.value to 0L })
    }

    /** Adds these plays (times in ms, 0 = unknown), in as few requests as the service allows. [done]: items sent so far. */
    suspend fun syncAdd(movies: Map<Int, Long>, episodes: Map<Int, Map<String, Long>>, done: (Int) -> Unit): Boolean = false

    /** About how many requests [syncAdd] needs for this much (for the preview). */
    fun syncRequests(movies: Int, episodes: Map<Int, Map<String, Long>>): Int = 0

    /** Requests one resume point takes (sent with [scrobble]). */
    val resumeRequests: Int get() = 1
}

/**
 * One account's history for Sync watch providers. Times in ms, 0 when the service didn't say.
 * [episodes]: show TMDb id -> "season:episode" (no specials). [resume]: "m:<tmdb>" or "e:<show>:<s>:<e>" -> percent, when.
 */
class SyncData(
    val movies: Map<Int, Long>,
    val episodes: Map<Int, Map<String, Long>>,
    val resume: Map<String, Pair<Float, Long>>,
    /** Shows counted as what this account has, but never copied from it (Simkl's anime: numbered its own way). */
    val noCopy: Set<Int> = emptySet(),
)

/** An ISO time as ms (0 when missing or unreadable). */
fun isoToMs(s: String?): Long {
    if (s.isNullOrBlank()) return 0L
    return runCatching { java.time.Instant.parse(s).toEpochMilli() }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrNull() ?: 0L
}

fun msToIso(ms: Long): String = java.time.Instant.ofEpochMilli(ms).toString()

/**
 * Trakt-style history bodies ({ movies: [...], shows: [{ ids, seasons: [{ number, episodes: [...] }] }] }),
 * [size] items each (a movie or an episode is one item). [stamp] puts the time on an item (or leaves it out).
 */
fun historyBatches(
    movies: Map<Int, Long>,
    episodes: Map<Int, Map<String, Long>>,
    size: Int,
    stamp: (org.json.JSONObject, Long) -> Unit,
    show: (org.json.JSONObject) -> Unit = {},
): List<Pair<org.json.JSONObject, Int>> {
    val out = mutableListOf<Pair<org.json.JSONObject, Int>>()
    var body = org.json.JSONObject(); var count = 0
    fun flush() { if (count > 0) out += body to count; body = org.json.JSONObject(); count = 0 }
    fun arr(key: String) = body.optJSONArray(key) ?: org.json.JSONArray().also { body.put(key, it) }
    movies.forEach { (id, at) ->
        if (count >= size) flush()
        arr("movies").put(org.json.JSONObject().put("ids", org.json.JSONObject().put("tmdb", id)).also { stamp(it, at) })
        count++
    }
    episodes.forEach { (showId, eps) ->
        val parsed = eps.mapNotNull { (k, at) -> k.split(":").takeIf { it.size == 2 }?.let { p -> p[0].toIntOrNull()?.let { s -> p[1].toIntOrNull()?.let { e -> Triple(s, e, at) } } } }
            .sortedWith(compareBy({ it.first }, { it.second }))
        var i = 0
        while (i < parsed.size) {
            if (count >= size) flush()
            val take = parsed.subList(i, minOf(parsed.size, i + (size - count)))
            val o = org.json.JSONObject().put("ids", org.json.JSONObject().put("tmdb", showId)).also(show)
            val seasons = org.json.JSONArray()
            take.groupBy { it.first }.toSortedMap().forEach { (sn, list) ->
                seasons.put(org.json.JSONObject().put("number", sn).put("episodes", org.json.JSONArray().apply {
                    list.forEach { (_, en, at) -> put(org.json.JSONObject().put("number", en).also { stamp(it, at) }) }
                }))
            }
            arr("shows").put(o.put("seasons", seasons))
            count += take.size
            i += take.size
        }
    }
    flush()
    return out
}

/** What a list change came back with. [error] is the service's reason when it refused. */
data class ListResult(val ok: Boolean, val error: String? = null)

/**
 * A service with lists of titles (Trakt, MDBList, PunchPlay). Menus ask every linked one, so
 * "Add to list…" shows each service's lists under its name.
 */
interface ListService {
    /** Same id as the service's account ("trakt", "mdblist"…); also [TraktList.service]. */
    val id: String
    val name: String
    val linked: Boolean
    /** Lists can be liked (Trakt). */
    val canLike: Boolean
    /** New lists can be made from ValFlix. */
    val canCreate: Boolean get() = false
    suspend fun myLists(): List<TraktList>
    suspend fun listItems(user: String, listId: String): List<Ref>
    suspend fun addToList(list: TraktList, type: MediaType, tmdbId: Int): ListResult
    suspend fun removeFromList(list: TraktList, type: MediaType, tmdbId: Int): ListResult
    /** Makes a new (private) list; the result carries the list when it worked. */
    suspend fun createList(name: String): Pair<ListResult, TraktList?> = ListResult(false, "Not supported") to null
    suspend fun likedLists(): List<TraktList> = emptyList()
    suspend fun like(list: TraktList): ListResult = ListResult(false, "Not supported")
    suspend fun unlike(list: TraktList): ListResult = ListResult(false, "Not supported")
    /** Public lists matching [query] (empty when the service has no list search). */
    suspend fun searchLists(query: String): List<TraktList> = emptyList()
    /**
     * This list is the service's watchlist itself (PunchPlay keeps it as a list). "Add to list…" already
     * offers the watchlist first, so a list like this would show a second "Watchlist" there.
     */
    fun isWatchlist(list: TraktList): Boolean = false
}

/** The id [WatchlistAsList] gives a service's watchlist, so "Add to list…" can show it beside the real lists. */
const val WATCHLIST_ID = "__watchlist__"

/** A service's watchlist dressed as a list, for "Add to list…". */
class WatchlistAsList(private val tracker: WatchTracker) : ListService {
    override val id get() = tracker.id
    override val name get() = tracker.name
    override val linked get() = tracker.linked
    override val canLike = false
    private val list get() = TraktList("Watchlist", "", "", WATCHLIST_ID, 0, 0, "", service = tracker.id)

    override suspend fun myLists(): List<TraktList> = listOf(list)

    override suspend fun listItems(user: String, listId: String): List<Ref> =
        (tracker.row(RowKind.WATCHLIST_MOVIES).orEmpty() + tracker.row(RowKind.WATCHLIST_SHOWS).orEmpty())
            .map { it.type to it.tmdbId }.distinct()

    override suspend fun addToList(list: TraktList, type: MediaType, tmdbId: Int): ListResult =
        if (tracker.addToWatchlist(type, tmdbId)) ListResult(true) else ListResult(false, "${tracker.name} didn't accept that")

    override suspend fun removeFromList(list: TraktList, type: MediaType, tmdbId: Int): ListResult =
        if (tracker.removeFromWatchlist(type, tmdbId)) ListResult(true) else ListResult(false, "${tracker.name} didn't accept that")
}
