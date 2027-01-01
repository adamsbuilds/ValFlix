package com.adamsbuilds.valflix.tmdb

import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.intOrNull
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.core.urlEncode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

enum class MediaType(val path: String) {
    MOVIE("movie"), TV("tv");

    companion object {
        fun of(s: String?): MediaType? = when (s) {
            "movie", "movies" -> MOVIE
            "tv", "show", "shows", "series" -> TV
            else -> null
        }
    }
}

data class MediaItem(
    val type: MediaType,
    val id: Int,
    val title: String,
    val overview: String = "",
    val posterPath: String? = null,
    val backdropPath: String? = null,
    val year: String = "",
    val rating: Double = 0.0,
    /** Extra card line in personal rows, e.g. "S2 E4". */
    val subtitle: String = "",
    /** 0..1 when the card is about something part-watched. */
    val progress: Float? = null,
    /** The episode's own picture, for a landscape card about one episode (Continue Watching, Next Episode). */
    val stillPath: String? = null,
    /** TMDb genre ids and original language, for telling anime apart (empty/blank when not known). */
    val genreIds: List<Int> = emptyList(),
    val originalLanguage: String = "",
    /** Full release / first-air date ("2024-12-07") when TMDb gave one, for rows sorted by date. */
    val releaseDate: String = "",
)

data class CastMember(val name: String, val character: String, val profilePath: String?, val id: Int = 0)

/** A cast/crew member's page: who they are and what they've been in. */
data class Person(
    val id: Int,
    val name: String,
    val profilePath: String?,
    val biography: String,
    val knownFor: String,
    val birthday: String,
    val deathday: String,
    val placeOfBirth: String,
    val movies: List<MediaItem>,
    val shows: List<MediaItem>,
    val crew: List<MediaItem>,
)
/** An episode TMDb names as a show's last aired or next to air (airDate may be blank when it isn't known). */
data class AirMark(val season: Int, val episode: Int, val airDate: String)

data class SeasonInfo(val number: Int, val name: String, val episodeCount: Int, val posterPath: String?)
data class Episode(
    val season: Int,
    val number: Int,
    val name: String,
    val overview: String,
    val stillPath: String?,
    val airDate: String,
    val runtime: Int,
    /** TMDb's score for this episode (0–10), and how many votes it's from (0 = not rated yet). */
    val rating: Double = 0.0,
    val votes: Int = 0,
    /** Out before TMDb's date (some service has it early): [airDate] is then the earlier one. */
    val early: Boolean = false,
)

data class Details(
    val item: MediaItem,
    val imdbId: String?,
    val runtime: Int,
    val genres: List<String>,
    val logoPath: String?,
    val tagline: String,
    val certification: String,
    val trailerKey: String?,
    val seasons: List<SeasonInfo>,
    val cast: List<CastMember>,
    val recommendations: List<MediaItem>,
    val status: String,
    /** Every YouTube trailer/teaser, best first; the player tries the next one if one won't load. */
    val trailerKeys: List<String> = listOfNotNull(trailerKey),
    val originalTitle: String = "",
    val originalLanguage: String = "",
    /** Other names in Latin letters (romaji, the US title…), for scrapers that search by name. */
    val altTitles: List<String> = emptyList(),
    /** Every name TMDb has for it in Latin letters, to recognize releases by (searches only use [altTitles]). */
    val allNames: List<String> = emptyList(),
    /** A show's newest aired episode and its next scheduled one, as TMDb has them. */
    val lastAired: AirMark? = null,
    val nextAiring: AirMark? = null,
    /** Everything else TMDb knows, for the Details block and the Info page. */
    val info: TitleInfo = TitleInfo(),
) {
    /** Japanese animation (anime-only searches and anime numbering apply). */
    val isAnime: Boolean get() = "Animation" in genres && originalLanguage in setOf("ja", "zh", "ko")
}

/** A collection found by search: enough for its tile. */
data class CollectionHit(val id: Int, val name: String, val posterPath: String?, val backdropPath: String?)

/** A TMDb collection: films that belong together ("The Dark Knight Collection"), in release order. */
data class MovieCollection(
    val id: Int, val name: String, val overview: String, val posterPath: String?, val backdropPath: String?,
    val parts: List<MediaItem>,
) {
    /** Films that are out (released on or before today). */
    fun released(today: String = java.time.LocalDate.now().toString()): List<MediaItem> =
        parts.filter { it.releaseDate.isNotBlank() && it.releaseDate <= today }
}

/** One release in one country: when, how (in theaters, digital, disc…), its age rating there and a note. */
data class ReleaseLine(val country: String, val countryCode: String, val date: String, val kind: String, val rating: String, val note: String)

/** One crew job and who did it ("Director" → Denis Villeneuve). */
data class CrewJob(val job: String, val names: List<String>)

/**
 * The facts on a title's Info page, read from the same TMDb answer as the rest of its page (no
 * extra request). Names, not codes: countries and languages as people say them.
 */
data class TitleInfo(
    val originCountries: List<String> = emptyList(),
    val originalLanguage: String = "",
    val spokenLanguages: List<String> = emptyList(),
    /** Movie: release date. Show: first air date (yyyy-mm-dd). */
    val released: String = "",
    val lastAirDate: String = "",
    val releases: List<ReleaseLine> = emptyList(),
    val studios: List<String> = emptyList(),
    val networks: List<String> = emptyList(),
    val productionCountries: List<String> = emptyList(),
    val budget: Long = 0,
    val revenue: Long = 0,
    val collection: String = "",
    /** The TMDb collection (box set) a movie belongs to, 0 when none. */
    val collectionId: Int = 0,
    val crew: List<CrewJob> = emptyList(),
    val createdBy: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val seasons: Int = 0,
    val episodes: Int = 0,
    /** A show's kind: Scripted, Miniseries, Reality, Documentary… */
    val showType: String = "",
    val voteAverage: Double = 0.0,
    val voteCount: Int = 0,
    val homepage: String = "",
    val tmdbId: Int = 0,
    val imdbId: String = "",
    val tvdbId: String = "",
    val wikidataId: String = "",
    /** Other names it's known by, with the country ("Japan · デューン 砂の惑星 PART2"). */
    val otherTitles: List<String> = emptyList(),
)

/** A titled row of items, with the TMDb path it came from so it can load more pages. */
data class Shelf(
    val title: String,
    val items: List<MediaItem>,
    val path: String? = null,
    val landscape: Boolean = false,
    /** A row of Trakt lists (tiles that open a list) instead of titles. */
    val lists: List<com.adamsbuilds.valflix.accounts.TraktList>? = null,
    /** Picking a card goes straight to its sources (Continue Watching, Next Episode, Movies in Progress). */
    val direct: Boolean = false,
    /** Loads more cards as the row is scrolled to its end (null: the row is complete as it is). */
    val feed: com.adamsbuilds.valflix.ui.RowFeed? = null,
    /** A debrid cloud row in Library (the debrid's id). */
    val cloud: String? = null,
    /** The row's id when it can be sorted (Sort By in its cards' menu): watchlists, lists, collections, favorites, clouds. */
    val sortKey: String? = null,
    /** A row of movie collections (box sets) as tiles that open the collection page. */
    val collections: List<CollectionHit>? = null,
    /** A browse or recommendation row: titles you hid with Hide from Home are left out of it. */
    val hideable: Boolean = false,
    /** The page's first row while it's still loading: its place is held, with nothing in it yet. */
    val waiting: Boolean = false,
)

class Tmdb(private val prefs: Prefs) {
    /**
     * Recent TMDb answers. Kept to the most recently used ones: details/cast pages can be large,
     * and an ever-growing cache ran a 32-bit TV with a small memory limit out of memory.
     */
    private val cache = object : LinkedHashMap<String, Pair<Long, JSONObject>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, JSONObject>>?) = size > CACHE_SIZE
    }
    private fun cached(url: String): Pair<Long, JSONObject>? = synchronized(cache) { cache[url] }
    private fun keep(url: String, json: JSONObject) = synchronized(cache) { cache[url] = System.currentTimeMillis() to json }

    /**
     * Pages of TMDb lists, already turned into cards. Kept apart from [cache] (and far smaller than the
     * raw answers), so the many rows and endless scrolling don't push each other's pages out.
     */
    private val pages = object : LinkedHashMap<String, Triple<Long, List<MediaItem>, Int>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Triple<Long, List<MediaItem>, Int>>?) = size > PAGE_CACHE_SIZE
    }

    /** Titles' keyword ids (for the anime check): tiny, so many are kept. */
    private val keywords = object : LinkedHashMap<String, Pair<Long, Set<Int>>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Set<Int>>>?) = size > KEYWORD_CACHE_SIZE
    }
    private val gate = Semaphore(8)

    val hasKey: Boolean get() = prefs.tmdbKey.isNotBlank()

    companion object {
        const val IMG = "https://image.tmdb.org/t/p/"
        private const val CACHE_SIZE = 120
        private const val PAGE_CACHE_SIZE = 300
        private const val KEYWORD_CACHE_SIZE = 3000
        private const val LIST_TTL = 15 * 60_000L
        /** A TMDb picture's address (or [path] itself when it's already a whole address, from TVmaze). */
        fun img(path: String?, size: String = "w780"): String? = path?.let { if (it.startsWith("http")) it else "$IMG$size$it" }
    }

    /** A show's IMDb and TheTVDB ids (for looking it up on TVmaze). */
    suspend fun showIds(id: Int): Pair<String?, Int?> {
        val o = call("tv/$id/external_ids", ttlMs = 24 * 60 * 60_000L) ?: return null to null
        return o.str("imdb_id")?.takeIf { it.startsWith("tt") } to o.optInt("tvdb_id", 0).takeIf { it > 0 }
    }

    /** The IMDb id TMDb has for a title right now (not the saved copy: it may have been added since). */
    suspend fun freshImdbId(type: MediaType, id: Int): String? {
        val kind = if (type == MediaType.MOVIE) "movie" else "tv"
        return call("$kind/$id/external_ids", ttlMs = 0)?.str("imdb_id")?.takeIf { it.startsWith("tt") }
    }

    private fun url(path: String, params: String): String? {
        val key = prefs.tmdbKey
        if (key.isBlank()) return null
        val sep = if (path.contains("?")) "&" else "?"
        return buildString {
            append("https://api.themoviedb.org/3/").append(path).append(sep).append("language=en-US")
            if (params.isNotBlank()) append("&").append(params)
            if (key.length <= 60) append("&api_key=").append(key)
        }
    }

    /** Asks TMDb, reading the answer off the main thread (big answers held up the screen). */
    private suspend fun fetch(url: String): JSONObject? {
        val key = prefs.tmdbKey
        val headers = if (key.length > 60) mapOf("Authorization" to "Bearer $key") else emptyMap()
        val res = gate.withPermit { Http.get(url, headers) }
        if (!res.ok) return null
        return withContext(Dispatchers.Default) { res.obj() }
    }

    private suspend fun call(path: String, params: String = "", ttlMs: Long = 15 * 60_000L): JSONObject? {
        val url = url(path, params) ?: return null
        cached(url)?.let { (t, json) -> if (System.currentTimeMillis() - t < ttlMs) return json }
        val json = fetch(url)
        if (json != null) keep(url, json)
        return json
    }

    private fun parseItem(o: JSONObject, forced: MediaType? = null): MediaItem? {
        val type = forced ?: MediaType.of(o.str("media_type")) ?: return null
        val id = o.intOrNull("id") ?: return null
        val title = o.str("title") ?: o.str("name") ?: return null
        val date = o.str("release_date") ?: o.str("first_air_date") ?: ""
        return MediaItem(
            type = type,
            id = id,
            title = title,
            overview = o.optString("overview", ""),
            posterPath = o.str("poster_path"),
            backdropPath = o.str("backdrop_path"),
            year = date.take(4),
            rating = o.optDouble("vote_average", 0.0),
            // Lists give genre_ids; a title's own record gives genres with names.
            genreIds = o.optJSONArray("genre_ids")?.let { a -> (0 until a.length()).map { a.optInt(it) } }
                ?: o.optJSONArray("genres")?.objects()?.mapNotNull { it.intOrNull("id") }.orEmpty(),
            originalLanguage = o.optString("original_language", ""),
            releaseDate = date,
        )
    }

    suspend fun list(path: String, page: Int = 1): List<MediaItem> = listPage(path, page).first

    /**
     * A movie's releases in every country as (TMDb release type, date): 1 premiere, 2 limited theatrical,
     * 3 theatrical, 4 digital, 5 disc, 6 TV. Null when TMDb didn't answer. Not kept in [cache]: the
     * answer worked out from it is kept by [com.adamsbuilds.valflix.ui.Watchable].
     */
    suspend fun releaseDates(id: Int): List<Pair<Int, String>>? {
        val json = fetch(url("movie/$id/release_dates", "") ?: return null) ?: return null
        return json.optJSONArray("results")?.objects().orEmpty().flatMap { c ->
            c.optJSONArray("release_dates")?.objects().orEmpty().mapNotNull { r ->
                r.optString("release_date").take(10).takeIf { it.length == 10 }?.let { r.optInt("type") to it }
            }
        }
    }

    /** One page of a TMDb list, and how many pages it has (0 when the call failed). */
    suspend fun listPage(path: String, page: Int = 1): Pair<List<MediaItem>, Int> {
        val forced = when {
            path.startsWith("movie/") || path.startsWith("discover/movie") || path.startsWith("trending/movie") -> MediaType.MOVIE
            path.startsWith("tv/") || path.startsWith("discover/tv") || path.startsWith("trending/tv") -> MediaType.TV
            else -> null
        }
        val url = url(path, "page=$page") ?: return emptyList<MediaItem>() to 0
        synchronized(pages) { pages[url] }?.let { (t, items, total) -> if (System.currentTimeMillis() - t < LIST_TTL) return items to total }
        val json = fetch(url) ?: return emptyList<MediaItem>() to 0
        val items = withContext(Dispatchers.Default) {
            json.optJSONArray("results")?.objects()?.mapNotNull { parseItem(it, forced) } ?: emptyList()
        }
        // TMDb serves at most 500 pages of any list.
        val total = json.optInt("total_pages", 1).coerceAtMost(500)
        synchronized(pages) { pages[url] = Triple(System.currentTimeMillis(), items, total) }
        return items to total
    }

    /** A title's TMDb keyword ids, kept for a month (they rarely change). */
    suspend fun keywordIds(type: MediaType, id: Int): Set<Int>? {
        val k = "${type.path}:$id"
        synchronized(keywords) { keywords[k] }?.let { (t, ids) -> if (System.currentTimeMillis() - t < 30L * 24 * 60 * 60_000L) return ids }
        val json = fetch(url("${type.path}/$id/keywords", "") ?: return null) ?: return null
        val arr = json.optJSONArray("keywords") ?: json.optJSONArray("results")
        val ids = arr?.objects()?.mapNotNull { it.intOrNull("id") }?.toSet() ?: emptySet()
        synchronized(keywords) { keywords[k] = System.currentTimeMillis() to ids }
        return ids
    }

    suspend fun shelves(defs: List<Pair<String, String>>): List<Shelf> = coroutineScope {
        defs.map { (title, path) -> async { Shelf(title, list(path), path) } }
            .map { it.await() }
            .filter { it.items.isNotEmpty() }
    }

    val homeShelves = listOf(
        "Trending This Week" to "trending/all/week",
        "Popular Movies" to "movie/popular",
        "Popular Shows" to "tv/popular",
        "In Theaters" to "movie/now_playing",
        "Airing This Week" to "tv/on_the_air",
        "Top Rated Movies" to "movie/top_rated",
        "Top Rated Shows" to "tv/top_rated",
    )

    val movieShelves = listOf(
        "Trending Movies" to "trending/movie/week",
        "Popular" to "movie/popular",
        "In Theaters" to "movie/now_playing",
        "Coming Soon" to "movie/upcoming",
        "Top Rated" to "movie/top_rated",
        "Action" to "discover/movie?with_genres=28&sort_by=popularity.desc",
        "Comedy" to "discover/movie?with_genres=35&sort_by=popularity.desc",
        "Science Fiction" to "discover/movie?with_genres=878&sort_by=popularity.desc",
        "Horror" to "discover/movie?with_genres=27&sort_by=popularity.desc",
        "Animation" to "discover/movie?with_genres=16&sort_by=popularity.desc",
        "Documentary" to "discover/movie?with_genres=99&sort_by=popularity.desc",
    )

    val tvShelves = listOf(
        "Trending Shows" to "trending/tv/week",
        "Popular" to "tv/popular",
        "Airing Today" to "tv/airing_today",
        "On The Air" to "tv/on_the_air",
        "Top Rated" to "tv/top_rated",
        "Drama" to "discover/tv?with_genres=18&sort_by=popularity.desc",
        "Comedy" to "discover/tv?with_genres=35&sort_by=popularity.desc",
        "Sci-Fi & Fantasy" to "discover/tv?with_genres=10765&sort_by=popularity.desc",
        "Crime" to "discover/tv?with_genres=80&sort_by=popularity.desc",
        "Animation" to "discover/tv?with_genres=16&sort_by=popularity.desc",
        "Reality" to "discover/tv?with_genres=10764&sort_by=popularity.desc",
    )

    suspend fun search(query: String): List<MediaItem> {
        if (query.isBlank()) return emptyList()
        val json = call("search/multi", "query=${query.urlEncode()}&include_adult=false", ttlMs = 5 * 60_000L) ?: return emptyList()
        return json.optJSONArray("results")?.objects()?.mapNotNull { parseItem(it) } ?: emptyList()
    }

    /** Collections (box sets) named like [query]: "harry potter" → Harry Potter Collection. */
    suspend fun searchCollections(query: String): List<CollectionHit> {
        if (query.isBlank()) return emptyList()
        val json = call("search/collection", "query=${query.urlEncode()}&include_adult=false", ttlMs = 5 * 60_000L) ?: return emptyList()
        return json.optJSONArray("results")?.objects().orEmpty().mapNotNull { o ->
            val id = o.intOrNull("id") ?: return@mapNotNull null
            CollectionHit(id, o.str("name") ?: return@mapNotNull null, o.str("poster_path"), o.str("backdrop_path"))
        }
    }

    /** TMDb's similar titles for a movie or show (two pages). */
    suspend fun similar(type: MediaType, id: Int): List<MediaItem> = (1..2).flatMap { page ->
        call("${type.path}/$id/similar", "page=$page", ttlMs = 24 * 3600_000L)?.optJSONArray("results")?.objects()?.mapNotNull { parseItem(it, type) }.orEmpty()
    }

    /** Movies or shows named [query], from [year] when it's known (0 = any). Kept a day. Null when TMDb couldn't be asked. */
    suspend fun searchTyped(query: String, type: MediaType, year: Int = 0): List<MediaItem>? {
        if (query.isBlank()) return emptyList()
        val y = if (year <= 0) "" else if (type == MediaType.MOVIE) "&year=$year" else "&first_air_date_year=$year"
        val json = call("search/${type.path}", "query=${query.urlEncode()}&include_adult=false$y", ttlMs = 24 * 3600_000L) ?: return null
        return json.optJSONArray("results")?.objects()?.mapNotNull { parseItem(it, type) } ?: emptyList()
    }

    /**
     * Every movie TMDb finds for [query] released in [year] (all pages, up to [maxPages]). Search goes
     * by title, so it finds titles whatever tags they have. Past years are kept a day; this year an hour.
     */
    suspend fun searchMoviesInYear(query: String, year: Int, maxPages: Int = 10): List<MediaItem> {
        val ttl = if (year >= java.time.LocalDate.now().year) 60 * 60_000L else 24 * 60 * 60_000L
        val out = ArrayList<MediaItem>()
        var page = 1
        var last = 1
        while (page <= last && page <= maxPages) {
            val json = call("search/movie", "query=${query.urlEncode()}&primary_release_year=$year&include_adult=false&page=$page", ttlMs = ttl) ?: break
            last = json.optInt("total_pages", 1)
            json.optJSONArray("results")?.objects()?.mapNotNullTo(out) { parseItem(it, MediaType.MOVIE) }
            page++
        }
        return out.distinctBy { it.id }
    }

    suspend fun person(id: Int): Person? {
        val o = call("person/$id", "append_to_response=combined_credits", ttlMs = 6 * 60 * 60_000L) ?: return null
        val credits = o.optJSONObject("combined_credits")
        fun parse(key: String) = credits?.optJSONArray(key)?.objects().orEmpty()
            .filter { it.str("poster_path") != null || it.str("backdrop_path") != null }
            // Talk shows and award shows the person only appeared on as themselves aren't what people look for.
            .filterNot { it.optString("character").contains("Self", true) && it.optString("media_type") == "tv" }
            .sortedByDescending { it.optDouble("popularity", 0.0) }
        val cast = parse("cast")
        val movies = cast.filter { it.optString("media_type") == "movie" }.mapNotNull { parseItem(it) }.distinctBy { it.id }
        val shows = cast.filter { it.optString("media_type") == "tv" }.mapNotNull { parseItem(it) }.distinctBy { it.id }
        val crew = parse("crew").mapNotNull { parseItem(it) }.distinctBy { it.type to it.id }
            .filterNot { c -> movies.any { it.id == c.id && it.type == c.type } || shows.any { it.id == c.id && it.type == c.type } }
        return Person(
            id = id,
            name = o.optString("name"),
            profilePath = o.str("profile_path"),
            biography = o.optString("biography").trim(),
            knownFor = o.optString("known_for_department"),
            birthday = o.optString("birthday").takeIf { it != "null" }.orEmpty(),
            deathday = o.optString("deathday").takeIf { it != "null" }.orEmpty(),
            placeOfBirth = o.optString("place_of_birth").takeIf { it != "null" }.orEmpty(),
            movies = movies.take(40),
            shows = shows.take(40),
            crew = crew.take(30),
        )
    }

    /** Light lookup used to turn Trakt/Simkl/MDBList ids into artwork-ready items. */
    /**
     * A title's card details, kept 6 hours in their own cache: the response cache holds only a few
     * full records, so rows of your history and watchlist used to look the same titles up again on
     * every visit. The card has the genres and language too, which is what decides anime or not.
     */
    suspend fun basic(type: MediaType, id: Int): MediaItem? {
        val k = "${type.path}:$id"
        synchronized(basicCache) { basicCache[k] }?.let { (t, item) -> if (System.currentTimeMillis() - t < 6 * 60 * 60_000L) return item }
        val json = call("${type.path}/$id", ttlMs = 6 * 60 * 60_000L) ?: return null
        val item = parseItem(json, type) ?: return null
        synchronized(basicCache) { basicCache[k] = System.currentTimeMillis() to item }
        return item
    }

    private val basicCache = object : LinkedHashMap<String, Pair<Long, MediaItem>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, MediaItem>>?) = size > 3000
    }

    suspend fun basics(refs: List<Pair<MediaType, Int>>): List<MediaItem> = coroutineScope {
        refs.distinct().map { (t, id) -> async { basic(t, id) } }.mapNotNull { it.await() }
    }

    suspend fun findByImdb(imdbId: String): MediaItem? {
        val json = call("find/$imdbId", "external_source=imdb_id", ttlMs = 24 * 60 * 60_000L) ?: return null
        json.optJSONArray("movie_results")?.objects()?.firstOrNull()?.let { return parseItem(it, MediaType.MOVIE) }
        json.optJSONArray("tv_results")?.objects()?.firstOrNull()?.let { return parseItem(it, MediaType.TV) }
        return null
    }

    /**
     * Regular episodes a show has had air so far (for its check mark), from the plain show record
     * with nothing appended, kept for 12 hours (1 when it's asked [again]): the count only moves when an episode airs.
     */
    suspend fun airedEpisodes(id: Int, again: Boolean = false): Int? {
        val json = call("${MediaType.TV.path}/$id", ttlMs = (if (again) 1 else 12) * 60 * 60_000L) ?: return null
        val seasons = json.optJSONArray("seasons")?.objects()?.mapNotNull { s ->
            s.intOrNull("season_number")?.let { it to s.optInt("episode_count", 0) }
        }.orEmpty()
        val last = lastOut(id, airMark(json.optJSONObject("last_episode_to_air")))
        return com.adamsbuilds.valflix.accounts.airedCount(seasons, last?.season, last?.episode)
    }

    /** A show's next and newest episodes by TMDb, where it has them dated, and whether the show is over. */
    data class Airing(val next: AirMark?, val ended: Boolean, val last: AirMark? = null)

    suspend fun airing(id: Int): Airing? {
        val json = call("${MediaType.TV.path}/$id", ttlMs = 12 * 60 * 60_000L) ?: return null
        return Airing(airMark(json.optJSONObject("next_episode_to_air")), json.optString("status") in setOf("Ended", "Canceled"),
            airMark(json.optJSONObject("last_episode_to_air")))
    }

    /**
     * Episodes of a show that are out before TMDb's date, with the earlier date ([EarlyAir] fills this in):
     * used for every season, last aired episode and aired count given out here.
     */
    var earlyDates: (Int) -> Map<Pair<Int, Int>, EarlyOut> = { emptyMap() }
    /** Pictures for episodes that have none here, by season and episode ([com.adamsbuilds.valflix.accounts.EpisodePictures]). */
    var episodePictures: (Int) -> Map<Pair<Int, Int>, String> = { emptyMap() }

    /** An episode out before TMDb's date: since when, and TVmaze's picture of it (TMDb often has none yet). */
    data class EarlyOut(val date: String, val picture: String = "")

    /** The newest episode out: TMDb's [mark], or a later one that's out early. */
    private fun lastOut(id: Int, mark: AirMark?): AirMark? {
        val (ep, out) = earlyDates(id).entries.maxWithOrNull(compareBy({ it.key.first }, { it.key.second })) ?: return mark
        if (mark != null && (mark.season > ep.first || (mark.season == ep.first && mark.episode >= ep.second))) return mark
        return AirMark(ep.first, ep.second, out.date)
    }

    /** A collection (box set: "Dune Collection") and its films, oldest first, unreleased ones last. */
    suspend fun collection(id: Int): MovieCollection? {
        val o = call("collection/$id", ttlMs = 6 * 60 * 60_000L) ?: return null
        val parts = o.optJSONArray("parts")?.objects().orEmpty().mapNotNull { parseItem(it, MediaType.MOVIE) }
            .sortedWith(compareBy<MediaItem> { it.releaseDate.isBlank() }.thenBy { it.releaseDate })
        if (parts.isEmpty()) return null
        return MovieCollection(id, o.optString("name"), o.optString("overview"), o.str("poster_path"), o.str("backdrop_path"), parts)
    }

    suspend fun details(type: MediaType, id: Int): Details? {
        val extra = if (type == MediaType.MOVIE) "release_dates" else "content_ratings"
        val json = call(
            "${type.path}/$id",
            "append_to_response=external_ids,images,credits,recommendations,videos,alternative_titles,keywords,$extra&include_image_language=en,null",
            ttlMs = 60 * 60_000L,
        ) ?: return null
        val item = parseItem(json, type) ?: return null

        val logos = json.optJSONObject("images")?.optJSONArray("logos")?.objects().orEmpty()
        val logo = (logos.firstOrNull { it.str("iso_639_1") == "en" && it.str("file_path")?.endsWith(".png") == true }
            ?: logos.firstOrNull { it.str("iso_639_1") == "en" }
            ?: logos.firstOrNull())?.str("file_path")

        val runtime = if (type == MediaType.MOVIE) json.optInt("runtime", 0)
        else json.optJSONArray("episode_run_time")?.optInt(0, 0) ?: 0

        val certification = if (type == MediaType.MOVIE) {
            json.optJSONObject("release_dates")?.optJSONArray("results")?.objects()
                ?.firstOrNull { it.str("iso_3166_1") == "US" }
                ?.optJSONArray("release_dates")?.objects()
                ?.mapNotNull { it.str("certification") }?.firstOrNull() ?: ""
        } else {
            json.optJSONObject("content_ratings")?.optJSONArray("results")?.objects()
                ?.firstOrNull { it.str("iso_3166_1") == "US" }?.str("rating") ?: ""
        }

        val videos = json.optJSONObject("videos")?.optJSONArray("results")?.objects().orEmpty()
        val trailer = (videos.firstOrNull { it.str("site") == "YouTube" && it.str("type") == "Trailer" && it.optBoolean("official") }
            ?: videos.firstOrNull { it.str("site") == "YouTube" && it.str("type") == "Trailer" }
            ?: videos.firstOrNull { it.str("site") == "YouTube" })?.str("key")
        val yt = videos.filter { it.str("site") == "YouTube" && it.str("key") != null }
        val trailerKeys = (listOfNotNull(trailer) + yt.sortedBy {
            when (it.str("type")) { "Trailer" -> if (it.optBoolean("official")) 0 else 1; "Teaser" -> 2; else -> 3 }
        }.mapNotNull { it.str("key") }).distinct().take(6)

        val seasons = json.optJSONArray("seasons")?.objects()?.mapNotNull {
            val n = it.intOrNull("season_number") ?: return@mapNotNull null
            SeasonInfo(n, it.str("name") ?: "Season $n", it.optInt("episode_count", 0), it.str("poster_path"))
        }?.filter { it.episodeCount > 0 }?.sortedBy { if (it.number == 0) 9999 else it.number }.orEmpty()

        val cast = json.optJSONObject("credits")?.optJSONArray("cast")?.objects()?.take(20)?.map {
            CastMember(it.optString("name"), it.optString("character"), it.str("profile_path"), it.optInt("id"))
        }.orEmpty()

        val recs = json.optJSONObject("recommendations")?.optJSONArray("results")?.objects()
            ?.mapNotNull { parseItem(it, type) }.orEmpty()

        val imdb = json.str("imdb_id") ?: json.optJSONObject("external_ids")?.str("imdb_id")

        return Details(
            item = item,
            imdbId = imdb,
            runtime = runtime,
            genres = json.optJSONArray("genres")?.objects()?.map { it.optString("name") }.orEmpty(),
            logoPath = logo,
            tagline = json.optString("tagline", ""),
            certification = certification,
            trailerKey = trailer,
            seasons = seasons,
            cast = cast,
            recommendations = recs,
            status = json.optString("status", ""),
            trailerKeys = trailerKeys,
            originalTitle = json.str("original_title") ?: json.str("original_name") ?: "",
            originalLanguage = json.optString("original_language", ""),
            altTitles = run {
                val alt = json.optJSONObject("alternative_titles")
                val list = (alt?.optJSONArray("titles") ?: alt?.optJSONArray("results"))?.objects().orEmpty()
                (listOfNotNull(json.str("original_title") ?: json.str("original_name")) +
                    list.sortedBy { if (it.optString("iso_3166_1") in setOf("US", "GB", "JP")) 0 else 1 }.map { it.optString("title") })
                    .map { it.trim() }.filter { t -> t.isNotBlank() && t.all { c -> c.code < 0x250 || c == '’' } && !t.equals(item.title, true) }
                    .distinctBy { it.lowercase() }.take(4)
            },
            allNames = run {
                val alt = json.optJSONObject("alternative_titles")
                val list = (alt?.optJSONArray("titles") ?: alt?.optJSONArray("results"))?.objects().orEmpty().map { it.optString("title") }
                (listOfNotNull(json.str("original_title") ?: json.str("original_name")) + list)
                    .map { it.trim() }.filter { t -> t.isNotBlank() && t.none { c -> c.isLetter() && c.code >= 0x250 && c.code !in 0x1E00..0x1EFF } && !t.equals(item.title, true) }
                    .distinctBy { it.lowercase() }
            },
            lastAired = if (type == MediaType.TV) lastOut(id, airMark(json.optJSONObject("last_episode_to_air"))) else null,
            nextAiring = airMark(json.optJSONObject("next_episode_to_air"))?.takeIf { (it.season to it.episode) !in earlyDates(id) },
            info = runCatching { titleInfo(json, type, id) }.getOrElse { TitleInfo(tmdbId = id) },
        )
    }

    /** Info page facts from a title's TMDb answer (see [TitleInfo]). */
    private fun titleInfo(json: JSONObject, type: MediaType, id: Int): TitleInfo {
        fun countryName(code: String): String =
            java.util.Locale("", code).getDisplayCountry(java.util.Locale.ENGLISH).ifBlank { code }
        fun names(arr: org.json.JSONArray?, key: String = "name") = arr?.objects()?.mapNotNull { it.str(key) }.orEmpty()
        val movie = type == MediaType.MOVIE
        val origin = json.optJSONArray("origin_country")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { c -> c.isNotBlank() } } }.orEmpty()
        val prodCountries = names(json.optJSONArray("production_countries"))
        val originLanguage = json.optString("original_language", "").let { code ->
            if (code.isBlank()) "" else json.optJSONArray("spoken_languages")?.objects()?.firstOrNull { it.str("iso_639_1") == code }?.str("english_name")
                ?: java.util.Locale(code).getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { code }
        }
        // Every release, the device's country first, then the US, then the rest by name.
        val home = java.util.Locale.getDefault().country.uppercase()
        val releases = if (movie) {
            val kinds = mapOf(1 to "Premiere", 2 to "In theaters (limited)", 3 to "In theaters", 4 to "Digital", 5 to "Disc", 6 to "TV")
            json.optJSONObject("release_dates")?.optJSONArray("results")?.objects().orEmpty().flatMap { c ->
                val code = c.optString("iso_3166_1")
                c.optJSONArray("release_dates")?.objects().orEmpty().map { r ->
                    ReleaseLine(countryName(code), code, r.optString("release_date").take(10), kinds[r.optInt("type")] ?: "Release",
                        r.optString("certification"), r.optString("note"))
                }
            }
        } else {
            json.optJSONObject("content_ratings")?.optJSONArray("results")?.objects().orEmpty().map { c ->
                val code = c.optString("iso_3166_1")
                ReleaseLine(countryName(code), code, "", "Rated", c.optString("rating"), "")
            }
        }.sortedWith(compareBy<ReleaseLine>({ if (it.countryCode == home) 0 else if (it.countryCode == "US") 1 else 2 }, { it.country }, { it.date }))
        // Crew by job, in the order people look for them; each name once per job.
        val jobs = listOf(
            "Director", "Screenplay", "Writer", "Story", "Novel", "Characters", "Teleplay",
            "Producer", "Executive Producer", "Original Music Composer", "Music", "Director of Photography",
            "Editor", "Casting", "Production Design", "Costume Design", "Visual Effects Supervisor",
        )
        val crewAll = json.optJSONObject("credits")?.optJSONArray("crew")?.objects().orEmpty()
        val crew = jobs.mapNotNull { job ->
            crewAll.filter { it.optString("job") == job }.mapNotNull { it.str("name") }.distinct().takeIf { it.isNotEmpty() }
                ?.let { CrewJob(if (job == "Novel") "Based on the novel by" else job, it.take(8)) }
        }
        val kw = json.optJSONObject("keywords")?.let { k -> k.optJSONArray("keywords") ?: k.optJSONArray("results") }
        val ext = json.optJSONObject("external_ids")
        val alt = json.optJSONObject("alternative_titles")?.let { a -> a.optJSONArray("titles") ?: a.optJSONArray("results") }?.objects().orEmpty()
        return TitleInfo(
            originCountries = (if (origin.isNotEmpty()) origin.map(::countryName) else prodCountries).distinct(),
            originalLanguage = originLanguage,
            spokenLanguages = names(json.optJSONArray("spoken_languages"), "english_name").distinct(),
            released = json.str(if (movie) "release_date" else "first_air_date").orEmpty(),
            lastAirDate = json.str("last_air_date").orEmpty(),
            releases = releases,
            studios = names(json.optJSONArray("production_companies")).distinct(),
            networks = names(json.optJSONArray("networks")).distinct(),
            productionCountries = prodCountries.distinct(),
            budget = json.optLong("budget", 0),
            revenue = json.optLong("revenue", 0),
            collection = json.optJSONObject("belongs_to_collection")?.str("name").orEmpty(),
            collectionId = json.optJSONObject("belongs_to_collection")?.optInt("id", 0) ?: 0,
            crew = crew,
            createdBy = names(json.optJSONArray("created_by")),
            keywords = names(kw).take(20),
            seasons = json.optInt("number_of_seasons", 0),
            episodes = json.optInt("number_of_episodes", 0),
            showType = json.optString("type", ""),
            voteAverage = json.optDouble("vote_average", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            voteCount = json.optInt("vote_count", 0),
            homepage = json.str("homepage").orEmpty(),
            tmdbId = id,
            imdbId = (json.str("imdb_id") ?: ext?.str("imdb_id")).orEmpty(),
            tvdbId = ext?.opt("tvdb_id")?.toString()?.takeIf { it.isNotBlank() && it != "null" && it != "0" }.orEmpty(),
            wikidataId = ext?.str("wikidata_id").orEmpty(),
            otherTitles = alt.mapNotNull { a ->
                val t = a.str("title") ?: return@mapNotNull null
                val c = a.optString("iso_3166_1")
                (if (c.isNotBlank()) countryName(c) + " · " else "") + t
            }.distinct().take(30),
        )
    }

    private fun airMark(o: JSONObject?): AirMark? {
        o ?: return null
        val season = o.intOrNull("season_number") ?: return null
        val episode = o.intOrNull("episode_number") ?: return null
        return AirMark(season, episode, o.optString("air_date", ""))
    }

    /** A season's episodes. One that's out before TMDb's date has the earlier date (see [earlyDates]). */
    suspend fun season(tvId: Int, season: Int): List<Episode> {
        val sooner = earlyDates(tvId)
        val pictures = episodePictures(tvId)
        return seasonAsDated(tvId, season).map { e -> if (e.stillPath != null) e else e.copy(stillPath = pictures[e.season to e.number]) }.map { e ->
            val out = sooner[e.season to e.number]
            if (out != null && (e.airDate.isBlank() || out.date < e.airDate))
                e.copy(airDate = out.date, early = true, stillPath = e.stillPath ?: out.picture.ifBlank { null }) else e
        }
    }

    /** A season with TMDb's own dates. */
    suspend fun seasonAsDated(tvId: Int, season: Int): List<Episode> {
        val json = call("tv/$tvId/season/$season", ttlMs = 60 * 60_000L) ?: return emptyList()
        return json.optJSONArray("episodes")?.objects()?.mapNotNull {
            Episode(
                season = season,
                number = it.intOrNull("episode_number") ?: return@mapNotNull null,
                name = it.optString("name"),
                overview = it.optString("overview"),
                stillPath = it.str("still_path"),
                airDate = it.optString("air_date", ""),
                runtime = it.optInt("runtime", 0),
                rating = it.optDouble("vote_average", 0.0).takeIf { v -> !v.isNaN() } ?: 0.0,
                votes = it.optInt("vote_count", 0),
            )
        }.orEmpty()
    }
}
