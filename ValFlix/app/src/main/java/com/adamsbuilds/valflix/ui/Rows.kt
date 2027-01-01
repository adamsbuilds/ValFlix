package com.adamsbuilds.valflix.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.accounts.RowEntry
import com.adamsbuilds.valflix.accounts.RowKind
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.AnimeRule
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Shelf
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope

/** The screens whose rows can be picked and ordered in Settings › Appearance › Rows. */
enum class Section(val key: String, val label: String) {
    HOME("home", "Home"),
    MOVIES("movies", "Movies"),
    TV("tv", "TV Shows"),
    ANIME("anime", "Anime"),
    LIBRARY("library", "Library");

    companion object {
        fun of(key: String): Section = entries.firstOrNull { it.key == key } ?: HOME
    }
}

/**
 * A TMDb row: one list, or several mixed together (anime is the anime tag plus Japanese animation;
 * True Crime is crime documentaries plus titles tagged true crime). Rows that are one plain list
 * keep the id "tmdb:<path>" they've always had, so saved layouts still find them; the others are
 * "tx:<name>" (a path with commas can't be an id, as layouts are saved comma-separated).
 */
private data class TmdbRow(
    val id: String,
    val title: String,
    val paths: List<String>,
    val titleMatch: Regex? = null,
    /** A row of title-search results for this, a year at a time (newest first), instead of [paths]. */
    val yearSearch: String? = null,
    val lang: Lang = Lang.ANY,
) {
    constructor(title: String, path: String, lang: Lang = Lang.ANY) : this("tmdb:$path", title, listOf(path), lang = lang)
}

/**
 * Which titles a TMDb row keeps by original language (Dec 2026): the everyday rows (popular, trending,
 * in theaters, coming soon, airing, genres) keep English-language titles, from any country; the Foreign
 * rows keep everything else. Anime, Top Rated Movies, the fantasy rows and UFC keep everything.
 */
private enum class Lang { ANY, ENGLISH, FOREIGN }

/** An everyday row, English-language titles only (its id is unchanged, so saved layouts keep it). */
private fun en(title: String, path: String) = TmdbRow(title, path, Lang.ENGLISH)

/** A Foreign row: the same list, everything not in English. Offered switched off, grouped at the end. */
private fun foreign(id: String, title: String, path: String) = TmdbRow("tx:$id", title, listOf(path), lang = Lang.FOREIGN)

private const val POP = "sort_by=popularity.desc"
private fun genre(kind: String, id: Int) = "discover/$kind?with_genres=$id&$POP"
private fun enGenre(title: String, kind: String, id: Int) = en(title, genre(kind, id))

/** An anime query twice over: by TMDb's anime tag, and as Japanese animation. */
private fun anime(kind: String, genres: String?, extra: String): List<String> = listOf(
    "discover/$kind?with_keywords=${AnimeRule.KEYWORD}" + (genres?.let { "&with_genres=$it" } ?: "") + "&$extra",
    "discover/$kind?with_genres=${AnimeRule.ANIMATION}" + (genres?.let { ",$it" } ?: "") + "&with_original_language=ja&$extra",
)

// TMDb keyword ids (checked against TMDb in Dec 2026): dark fantasy, sword and sorcery, grimdark;
// high fantasy, epic fantasy, medieval; fantasy world; true crime.
private const val DARK = "177895|234213|280188"
private const val EPIC = "211227|375250|161257|234213"
private const val TV_EPIC = "$EPIC|170362"
private const val TRUE_CRIME = 33722

// UFC cards are movies on TMDb, but many recent ones aren't tagged "ufc", so these rows search TMDb by
// title instead, a year at a time from this year back, newest event first (nothing not yet held).
private const val UFC_FIRST_YEAR = 1993

/** Home's extra TMDb rows (beside [Tmdb.homeShelves]). */
private val HOME_FOREIGN = listOf(
    foreign("home_foreign_trending", "Trending Foreign This Week", "trending/all/week"),
    foreign("home_foreign_movies", "Popular Foreign Movies", "movie/popular"),
    foreign("home_foreign_shows", "Popular Foreign Shows", "tv/popular"),
    foreign("home_foreign_theaters", "In Theaters · Foreign", "movie/now_playing"),
    foreign("home_foreign_on_air", "Airing This Week · Foreign", "tv/on_the_air"),
    foreign("home_foreign_top_shows", "Top Rated Foreign Shows", "tv/top_rated"),
)

private val HOME_EXTRA = listOf(
    // The numbered events (the old pay-per-views): "UFC 310: Pantoja vs. Asakura".
    TmdbRow("tx:home_ufc_events", "UFC Events", emptyList(), Regex("^UFC\\s*\\d+", RegexOption.IGNORE_CASE), yearSearch = "UFC"),
    // Fight Nights, plus the cards named for their network (UFC on ESPN / ABC / FOX…), which are fight nights too.
    TmdbRow("tx:home_ufc_fight_night", "UFC Fight Night", emptyList(), Regex("^UFC (Fight Night|on )", RegexOption.IGNORE_CASE), yearSearch = "UFC"),
)

private val MOVIE_ROWS = listOf(
    en("Trending Movies", "trending/movie/week"),
    en("Popular", "movie/popular"),
    en("In Theaters", "movie/now_playing"),
    en("Coming Soon", "movie/upcoming"),
    TmdbRow("Top Rated", "movie/top_rated"),
    enGenre("Action", "movie", 28),
    enGenre("Adventure", "movie", 12),
    enGenre("Animation", "movie", 16),
    enGenre("Comedy", "movie", 35),
    enGenre("Crime", "movie", 80),
    TmdbRow("tx:movie_dark_fantasy", "Dark Fantasy", listOf("discover/movie?with_genres=14&with_keywords=$DARK&without_genres=10751,35,16&$POP")),
    enGenre("Documentary", "movie", 99),
    enGenre("Drama", "movie", 18),
    TmdbRow("tx:movie_epic_fantasy", "Epic Fantasy", listOf("discover/movie?with_genres=14&with_keywords=$EPIC&without_genres=10751,35,16&$POP")),
    enGenre("Family", "movie", 10751),
    enGenre("Fantasy", "movie", 14),
    enGenre("History", "movie", 36),
    enGenre("Horror", "movie", 27),
    enGenre("Music", "movie", 10402),
    enGenre("Mystery", "movie", 9648),
    enGenre("Romance", "movie", 10749),
    enGenre("Science Fiction", "movie", 878),
    enGenre("Thriller", "movie", 53),
    TmdbRow("tx:movie_true_crime", "True Crime", listOf("discover/movie?with_keywords=$TRUE_CRIME&$POP", "discover/movie?with_genres=99,80&$POP"), lang = Lang.ENGLISH),
    enGenre("War", "movie", 10752),
    enGenre("Western", "movie", 37),
    // Foreign: everything the rows above leave out, grouped at the end of the list.
    foreign("movie_foreign_trending", "Trending Foreign Movies", "trending/movie/week"),
    foreign("movie_foreign_popular", "Popular Foreign Movies", "movie/popular"),
    foreign("movie_foreign_theaters", "In Theaters · Foreign", "movie/now_playing"),
    foreign("movie_foreign_upcoming", "Coming Soon · Foreign", "movie/upcoming"),
)

private val TV_ROWS = listOf(
    en("Trending Shows", "trending/tv/week"),
    en("Popular", "tv/popular"),
    en("Airing Today", "tv/airing_today"),
    en("On The Air", "tv/on_the_air"),
    en("Top Rated", "tv/top_rated"),
    enGenre("Action & Adventure", "tv", 10759),
    enGenre("Animation", "tv", 16),
    enGenre("Comedy", "tv", 35),
    enGenre("Crime", "tv", 80),
    TmdbRow("tx:tv_dark_fantasy", "Dark Fantasy", listOf("discover/tv?with_genres=10765&with_keywords=$DARK&without_genres=10751,35,16,10762&$POP")),
    enGenre("Documentary", "tv", 99),
    enGenre("Drama", "tv", 18),
    TmdbRow("tx:tv_epic_fantasy", "Epic Fantasy", listOf("discover/tv?with_genres=10765&with_keywords=$TV_EPIC&without_genres=10751,35,16,10762&$POP")),
    enGenre("Family", "tv", 10751),
    enGenre("Kids", "tv", 10762),
    enGenre("Mystery", "tv", 9648),
    enGenre("News", "tv", 10763),
    enGenre("Reality", "tv", 10764),
    enGenre("Sci-Fi & Fantasy", "tv", 10765),
    enGenre("Soap", "tv", 10766),
    enGenre("Talk", "tv", 10767),
    TmdbRow("tx:tv_true_crime", "True Crime", listOf("discover/tv?with_keywords=$TRUE_CRIME&$POP", "discover/tv?with_genres=99,80&$POP"), lang = Lang.ENGLISH),
    enGenre("War & Politics", "tv", 10768),
    enGenre("Western", "tv", 37),
    // Foreign: everything the rows above leave out, grouped at the end of the list.
    foreign("tv_foreign_trending", "Trending Foreign Shows", "trending/tv/week"),
    foreign("tv_foreign_popular", "Popular Foreign Shows", "tv/popular"),
    foreign("tv_foreign_today", "Airing Today · Foreign", "tv/airing_today"),
    foreign("tv_foreign_on_air", "On The Air · Foreign", "tv/on_the_air"),
    foreign("tv_foreign_top", "Top Rated Foreign Shows", "tv/top_rated"),
)

private const val ANIME_TRENDING = "tx:anime_trending"

private val ANIME_ROWS = listOf(
    // TMDb's trending can't be narrowed to anime: the anime is picked out of it, a few pages at a time.
    TmdbRow(ANIME_TRENDING, "Trending Anime", listOf("trending/tv/week", "trending/movie/week")),
    TmdbRow("tx:anime_popular", "Popular Anime", anime("tv", null, POP)),
    TmdbRow("tx:anime_today", "New Episodes Today", anime("tv", null, "air_date.gte={today}&air_date.lte={today}&timezone={tz}&$POP")),
    TmdbRow("tx:anime_season", "Airing This Season", anime("tv", null, "air_date.gte={seasonStart}&air_date.lte={seasonEnd}&timezone={tz}&$POP")),
    TmdbRow("tx:anime_top", "Top Rated", anime("tv", null, "sort_by=vote_average.desc&vote_count.gte=200")),
    TmdbRow("tx:anime_movies_popular", "Popular Anime Movies", anime("movie", null, POP)),
    TmdbRow("tx:anime_movies_top", "Top Rated Anime Movies", anime("movie", null, "sort_by=vote_average.desc&vote_count.gte=200")),
    TmdbRow("tx:anime_action", "Action & Adventure", anime("tv", "10759", POP) + anime("movie", "28", POP)),
    TmdbRow("tx:anime_comedy", "Comedy", anime("tv", "35", POP) + anime("movie", "35", POP)),
    TmdbRow("tx:anime_crime", "Crime", anime("tv", "80", POP) + anime("movie", "80", POP)),
    // The fantasy keywords on their own, as Japanese animation (the anime tag plus other keywords can't be asked for in one go).
    TmdbRow("tx:anime_dark_fantasy", "Dark Fantasy", listOf(
        "discover/tv?with_genres=16&with_original_language=ja&with_keywords=$DARK&$POP",
        "discover/movie?with_genres=16&with_original_language=ja&with_keywords=$DARK&$POP",
    )),
    TmdbRow("tx:anime_drama", "Drama", anime("tv", "18", POP) + anime("movie", "18", POP)),
    TmdbRow("tx:anime_epic_fantasy", "Epic Fantasy", listOf(
        "discover/tv?with_genres=16&with_original_language=ja&with_keywords=$EPIC&$POP",
        "discover/movie?with_genres=16&with_original_language=ja&with_keywords=$EPIC&$POP",
    )),
    TmdbRow("tx:anime_family", "Family", anime("tv", "10751", POP) + anime("movie", "10751", POP)),
    TmdbRow("tx:anime_fantasy_movies", "Fantasy Movies", anime("movie", "14", POP)),
    TmdbRow("tx:anime_horror_movies", "Horror Movies", anime("movie", "27", POP)),
    TmdbRow("tx:anime_kids", "Kids", anime("tv", "10762", POP)),
    TmdbRow("tx:anime_mystery", "Mystery", anime("tv", "9648", POP) + anime("movie", "9648", POP)),
    TmdbRow("tx:anime_romance_movies", "Romance Movies", anime("movie", "10749", POP)),
    TmdbRow("tx:anime_scifi", "Sci-Fi & Fantasy", anime("tv", "10765", POP) + anime("movie", "878", POP)),
)

/**
 * Every row ValFlix can show, by id: personal rows (from the watch provider and ValFlix's own resume
 * points), "svc:<service>:<collection row>" (one linked service's collection), "lists:<service>"
 * (a service's lists as tiles), "mdblist" (your MDBList lists), "fav_*" (your favorites), and TMDb rows
 * ("tmdb:<path>" or "tx:<name>").
 */
object Rows {
    init {
        // The weekly check of older shows (Trakt) found next episodes: Continue Watching / Next Episode reload.
        com.adamsbuilds.valflix.accounts.Trakt.onNextFound = { invalidatePersonal() }
        com.adamsbuilds.valflix.accounts.WeTrakr.onNextFound = { invalidatePersonal() }
    }

    private val personal = linkedMapOf(
        "continue" to RowKind.CONTINUE,
        "shows_next" to RowKind.SHOWS_NEXT,
        "movies_progress" to RowKind.MOVIES_IN_PROGRESS,
        "movies_recent" to RowKind.MOVIES_RECENT,
        "shows_recent" to RowKind.SHOWS_RECENT,
        "watchlist_movies" to RowKind.WATCHLIST_MOVIES,
        "watchlist_shows" to RowKind.WATCHLIST_SHOWS,
        "recs_movies" to RowKind.RECOMMENDED_MOVIES,
        "recs_shows" to RowKind.RECOMMENDED_SHOWS,
        "collection_movies" to RowKind.COLLECTION_MOVIES,
        "collection_shows" to RowKind.COLLECTION_SHOWS,
    )

    /** Anime's personal rows: movies and shows together, anime only. */
    private val animePersonal = linkedMapOf(
        "anime_recent" to listOf(RowKind.MOVIES_RECENT, RowKind.SHOWS_RECENT),
        "anime_watchlist" to listOf(RowKind.WATCHLIST_MOVIES, RowKind.WATCHLIST_SHOWS),
        "anime_recs" to listOf(RowKind.RECOMMENDED_MOVIES, RowKind.RECOMMENDED_SHOWS),
        "anime_collection" to listOf(RowKind.COLLECTION_MOVIES, RowKind.COLLECTION_SHOWS),
    )

    /** Your favorites (Library only). */
    private val favoriteRows = listOf("fav_movies", "fav_shows", "fav_anime", "fav_collections")

    private fun kindsOf(id: String): List<RowKind>? = personal[id]?.let { listOf(it) } ?: animePersonal[id]

    /**
     * Collections aren't a watch-provider row: Trakt, PunchPlay and MDBList each keep their own, so each
     * linked one offers its own ("svc:trakt:collection_movies"), and there's no generic Collection row.
     */
    private val collectionRows = setOf("collection_movies", "collection_shows", "anime_collection")

    /** Which sections a row belongs in. */
    private fun fits(id: String, section: Section) = when (id) {
        "movies_progress", "movies_recent", "watchlist_movies", "recs_movies", "collection_movies" ->
            section == Section.HOME || section == Section.MOVIES || section == Section.LIBRARY
        "shows_recent", "watchlist_shows", "recs_shows", "collection_shows" ->
            section == Section.HOME || section == Section.TV || section == Section.LIBRARY
        "shows_next" -> section != Section.MOVIES
        "continue" -> section == Section.HOME || section == Section.LIBRARY || section == Section.ANIME
        "anime_recent", "anime_watchlist", "anime_recs", "anime_collection" -> section == Section.ANIME
        "fav_movies", "fav_shows", "fav_anime", "fav_collections" -> section == Section.LIBRARY
        "trakt_lists", "trakt_liked" -> section == Section.HOME || section == Section.LIBRARY
        else -> true
    }

    /** Anime has its own tab (unless it's hidden), so Movies and TV Shows leave it out. */
    private fun animeApart(graph: AppGraph) = graph.prefs.animeTab

    /** Cards kept in a section: anime only in Anime, none in Movies/TV Shows; null keeps everything. */
    private fun animeKeep(graph: AppGraph, section: Section): Boolean? = when (section) {
        Section.ANIME -> true
        Section.MOVIES, Section.TV -> if (animeApart(graph)) false else null
        else -> null
    }

    /** One of your own Trakt lists as its own row: "tl:<owner>/<list id>" (Home and Library). */
    private fun ownListIds(graph: AppGraph, section: Section): List<String> =
        if ((section != Section.HOME && section != Section.LIBRARY) || !graph.trakt.linked) emptyList()
        else graph.trakt.cachedMyLists().map { "tl:${it.user}/${it.id}" }

    /**
     * Each linked service's collection ("svc:trakt:collection_movies"), offered switched off, only while
     * that service is linked. Every other personal row has one generic version that follows the watch provider.
     */
    private fun serviceRowIds(graph: AppGraph, section: Section): List<String> =
        graph.providers.linkedServices().flatMap { t ->
            collectionRows.filter { id -> fits(id, section) && kindsOf(id).orEmpty().any { it in t.rowKinds } }
                .map { "svc:${t.id}:$it" }
        }

    /** Whose collection an old generic Collection row becomes: the watch provider's if it has one, else the first linked one. */
    private fun collectionOwner(graph: AppGraph): String? {
        val has = { t: com.adamsbuilds.valflix.accounts.WatchTracker -> t.linked && com.adamsbuilds.valflix.accounts.RowKind.COLLECTION_MOVIES in t.rowKinds }
        return graph.providers.current.takeIf(has)?.id ?: graph.providers.linkedServices().firstOrNull(has)?.id
    }

    /**
     * Layouts saved before Dec 2026 could hold a named copy of every personal row ("svc:punchplay:watchlist_movies")
     * and generic Collection rows. A named copy of the watch provider's row, switched on, becomes the generic row in
     * that spot; named copies of other services' rows go (they weren't kept up to date); a generic Collection row
     * becomes the watch provider's own (or the first linked service with one). Where a row ends up twice, the
     * higher one stays, unless only the lower one was switched on. Its Sort By order comes along.
     */
    private fun migrate(graph: AppGraph, raw: List<Pair<String, Boolean>>): List<Pair<String, Boolean>> {
        val provider = graph.providers.current.id
        val owner = collectionOwner(graph)
        val out = ArrayList<Pair<String, Boolean>>()
        for ((id, on) in raw) {
            val parts = id.split(":")
            val mapped = when {
                id in collectionRows -> owner?.let { "svc:$it:$id" }
                parts.size == 3 && parts[0] == "svc" && parts[2] !in collectionRows -> parts[2].takeIf { parts[1] == provider && on }
                else -> id
            } ?: continue
            if (mapped != id && sortOf(graph.prefs, mapped).isBlank()) sortOf(graph.prefs, id).takeIf { it.isNotBlank() }?.let { graph.prefs.set("rowsort.$mapped", it) }
            val at = out.indexOfFirst { it.first == mapped }
            if (at < 0) out += mapped to on
            else if (!out[at].second && on) { out.removeAt(at); out += mapped to true }
        }
        return out
    }

    private fun isLegacy(id: String): Boolean {
        if (id in collectionRows) return true
        val parts = id.split(":")
        return parts.size == 3 && parts[0] == "svc" && parts[2] !in collectionRows
    }

    /** MDBList and PunchPlay lists as a row of tiles ("lists:mdblist"), Home and Library. */
    private fun listRowIds(graph: AppGraph, section: Section): List<String> =
        if (section != Section.HOME && section != Section.LIBRARY) emptyList()
        else graph.listServices().filter { it.id != "trakt" }.map { "lists:${it.id}" }

    /** "svc:<service>:<row>" -> the service and the personal row. */
    private fun serviceRow(graph: AppGraph, id: String): Pair<com.adamsbuilds.valflix.accounts.WatchTracker, String>? {
        val parts = id.split(":")
        if (parts.size != 3 || parts[0] != "svc") return null
        val t = graph.providers.services.firstOrNull { it.id == parts[1] } ?: return null
        return t to parts[2]
    }

    /** Rows that are about one particular episode or a resume point: landscape cards with a label/progress bar. */
    private val episodeRows = setOf("continue", "shows_next", "movies_progress")

    /** Rows whose cards go straight to sources instead of the details page. */
    private val directRows = setOf("continue", "shows_next", "movies_progress")

    /** Rows whose shows are cards about the show, not an episode. */
    private val showLevelRows = setOf("shows_recent", "anime_recent")

    /** Rows that can go on past what they first load (the service has more of them). */
    private val growingKinds = setOf(
        RowKind.MOVIES_RECENT, RowKind.SHOWS_RECENT, RowKind.WATCHLIST_MOVIES, RowKind.WATCHLIST_SHOWS,
        RowKind.RECOMMENDED_MOVIES, RowKind.RECOMMENDED_SHOWS,
    )

    private fun tmdbRows(graph: AppGraph, section: Section): List<TmdbRow> = when (section) {
        // Top Rated Movies keeps every language; the rest of Home's TMDb rows are English-language.
        Section.HOME -> graph.tmdb.homeShelves.map { (title, path) ->
            TmdbRow(title, path, if (path == "movie/top_rated") Lang.ANY else Lang.ENGLISH)
        } + HOME_EXTRA + HOME_FOREIGN
        Section.MOVIES -> MOVIE_ROWS
        Section.TV -> TV_ROWS
        Section.ANIME -> ANIME_ROWS
        Section.LIBRARY -> emptyList()
    }

    fun title(graph: AppGraph, id: String, section: Section): String {
        serviceRow(graph, id)?.let { (t, row) -> return "${t.name} · ${title(graph, row, section)}" }
        if (id.startsWith("lists:")) return "My ${graph.listService(id.removePrefix("lists:"))?.name ?: ""} lists".replace("  ", " ")
        if (id.startsWith("cloud:")) return "${graph.sources.cloud.service(id.removePrefix("cloud:"))?.name ?: "Debrid"} Cloud"
        if (id.startsWith("server:")) return "New on ${graph.servers.get(id.removePrefix("server:"))?.let { graph.servers.label(it) } ?: "your server"}"
        return baseTitle(graph, id, section)
    }

    private fun baseTitle(graph: AppGraph, id: String, section: Section): String = when (id) {
        "continue" -> "Continue Watching"
        "shows_next" -> "Next Episode"
        "movies_progress" -> if (section == Section.MOVIES) "In Progress" else "Movies in Progress"
        "movies_recent" -> if (section == Section.MOVIES) "Recently Watched" else "Recently Watched Movies"
        "shows_recent" -> if (section == Section.TV) "Recently Watched" else "Recently Watched Shows"
        "watchlist_movies" -> if (section == Section.MOVIES) "Watchlist" else "Watchlist · Movies"
        "watchlist_shows" -> if (section == Section.TV) "Watchlist" else "Watchlist · Shows"
        "recs_movies" -> if (section == Section.MOVIES) "Recommended for You" else "Recommended Movies"
        "recs_shows" -> if (section == Section.TV) "Recommended for You" else "Recommended Shows"
        "anime_recent" -> "Recently Watched"
        "anime_watchlist" -> "Watchlist"
        "anime_recs" -> "Recommended for You"
        "anime_collection" -> "Collection"
        "fav_movies" -> "Favorite Movies"
        "fav_shows" -> "Favorite Shows"
        "fav_anime" -> "Favorite Anime"
        "fav_collections" -> "Favorite Collections"
        "mdblist" -> "MDBList lists"
        "collection_movies" -> if (section == Section.MOVIES) "Collection" else "Movie Collection"
        "collection_shows" -> if (section == Section.TV) "Collection" else "TV Show Collection"
        "trakt_lists" -> "My Trakt lists"
        "trakt_liked" -> "Liked Trakt lists"
        else -> if (id.startsWith("tl:")) graph.trakt.cachedMyLists().firstOrNull { "tl:${it.user}/${it.id}" == id }?.name ?: "Trakt list"
        else tmdbRows(graph, section).firstOrNull { it.id == id }?.title ?: id
    }

    /** Short note under a row's name in Settings. */
    fun note(id: String): String? = when (id) {
        "continue" -> "Part-watched movies and episodes, plus the next episode of shows you're watching"
        "shows_next" -> "The episode in progress, or the next one, for each show you're watching"
        "movies_progress" -> "Movies you stopped part-way through"
        "movies_recent", "shows_recent", "anime_recent" -> "From your watch history"
        "watchlist_movies", "watchlist_shows", "anime_watchlist" -> "From your watch provider"
        "recs_movies", "recs_shows", "anime_recs" -> "Recommendations from your watch provider"
        "fav_movies", "fav_shows", "fav_anime" -> "Titles you favorited, newest first (kept on this device)"
        "fav_collections" -> "Movie collections you favorited (the heart on a collection's page), newest first"
        "mdblist" -> "Up to four of your MDBList lists"
        "trakt_lists" -> "All your Trakt lists in one row; pick one to open it"
        "trakt_liked" -> "Lists you liked on Trakt in one row; pick one to open it"
        "tx:movie_dark_fantasy", "tx:tv_dark_fantasy", "tx:anime_dark_fantasy" -> "Fantasy TMDb tags dark fantasy or sword and sorcery"
        "tx:movie_epic_fantasy", "tx:tv_epic_fantasy", "tx:anime_epic_fantasy" -> "Fantasy TMDb tags high or epic fantasy, medieval, or sword and sorcery"
        "tx:movie_true_crime", "tx:tv_true_crime" -> "Crime documentaries and titles TMDb tags true crime"
        ANIME_TRENDING -> "The anime among TMDb's trending titles this week"
        "tx:home_ufc_events" -> "Numbered UFC events (the pay-per-views), newest first"
        "tx:home_ufc_fight_night" -> "UFC Fight Night and UFC on ESPN/ABC cards, newest first"
        "tmdb:movie/top_rated" -> "From TMDb, every language"
        else -> when {
            "_foreign_" in id -> "From TMDb: titles in languages other than English"
            id.startsWith("tmdb:") || id.startsWith("tx:") -> "From TMDb"
            id.startsWith("tl:") -> "Your Trakt list"
            id.startsWith("svc:") -> "Your collection on this service, newest first"
            id.startsWith("lists:") -> "All your lists from this service in one row; pick one to open it"
            id.startsWith("server:") -> "The latest added to your own server (Settings › My servers)"
            id.startsWith("cloud:") -> "Videos in this debrid's cloud (Scrape debrid cloud), matched to titles where they can be"
            else -> null
        }
    }

    /** Every row a section can show right now (some only once a service is linked). */
    private fun offered(graph: AppGraph, section: Section): List<String> {
        val ids = ArrayList<String>()
        ids += (personal.keys + animePersonal.keys + favoriteRows).filter { fits(it, section) && it !in collectionRows }
        if (graph.trakt.linked) ids += listOf("trakt_lists", "trakt_liked").filter { fits(it, section) }
        if (graph.mdblist.linked) ids += "mdblist"
        ids += tmdbRows(graph, section).map { it.id }
        ids += ownListIds(graph, section)
        ids += serviceRowIds(graph, section)
        ids += listRowIds(graph, section)
        // Your debrid clouds (Library only), while Scrape debrid cloud is on.
        if (section == Section.LIBRARY) ids += graph.sources.cloud.active().map { "cloud:${it.id}" } + graph.servers.active().map { "server:${it.id}" }
        return ids.distinct()
    }

    /**
     * Each section's rows for a new install, in order, with whether each starts shown (settled in the
     * Dec 2026 rows sheet). "tl:*", "svc:*" and "lists:*" stand for every row of that kind.
     */
    private fun defaultOrder(section: Section): List<Pair<String, Boolean>> {
        fun on(vararg ids: String) = ids.map { it to true }
        fun off(vararg ids: String) = ids.map { it to false }
        fun t(path: String) = "tmdb:$path"
        return when (section) {
            Section.HOME -> on("continue", t("trending/all/week"), "shows_next", "watchlist_movies", "watchlist_shows", "recs_movies", "recs_shows",
                t("movie/popular"), t("tv/popular")) +
                off(t("movie/now_playing"), t("tv/on_the_air")) +
                on(t("movie/top_rated"), t("tv/top_rated")) +
                off("movies_progress", "movies_recent", "shows_recent", "trakt_lists", "trakt_liked",
                    "tl:*", "mdblist", "lists:mdblist", "lists:punchplay", "lists:wetrakr", "svc:*", "tx:home_ufc_events", "tx:home_ufc_fight_night") +
                off(*HOME_FOREIGN.map { it.id }.toTypedArray())
            Section.MOVIES -> on("movies_progress", "movies_recent", "watchlist_movies", t("trending/movie/week"), t("movie/popular")) +
                off(t("movie/now_playing"), t("movie/upcoming")) +
                on(t("movie/top_rated"), t(genre("movie", 28))) +
                off(t(genre("movie", 12))) + on(t(genre("movie", 16)), t(genre("movie", 35))) +
                off(t(genre("movie", 80)), "tx:movie_dark_fantasy") + on(t(genre("movie", 99))) +
                off(t(genre("movie", 18)), "tx:movie_epic_fantasy") + on(t(genre("movie", 10751))) +
                off(t(genre("movie", 14)), t(genre("movie", 36))) + on(t(genre("movie", 27))) +
                off(t(genre("movie", 10402)), t(genre("movie", 9648))) +
                on(t(genre("movie", 10749)), t(genre("movie", 878)), t(genre("movie", 53))) +
                off("tx:movie_true_crime", t(genre("movie", 10752)), t(genre("movie", 37))) +
                on("recs_movies") + off("mdblist", "svc:*") +
                off(*MOVIE_ROWS.filter { it.lang == Lang.FOREIGN }.map { it.id }.toTypedArray())
            Section.TV -> on("shows_next", "shows_recent", "watchlist_shows", t("trending/tv/week"), t("tv/popular"), t("tv/airing_today"),
                t("tv/on_the_air"), t("tv/top_rated")) +
                off(t(genre("tv", 10759))) + on(t(genre("tv", 16)), t(genre("tv", 35)), t(genre("tv", 80))) +
                off("tx:tv_dark_fantasy", t(genre("tv", 99))) + on(t(genre("tv", 18))) +
                off("tx:tv_epic_fantasy", t(genre("tv", 10751)), t(genre("tv", 10762)), t(genre("tv", 9648)), t(genre("tv", 10763))) +
                on(t(genre("tv", 10764)), t(genre("tv", 10765))) +
                off(t(genre("tv", 10766)), t(genre("tv", 10767)), "tx:tv_true_crime", t(genre("tv", 10768)), t(genre("tv", 37))) +
                on("recs_shows") + off("mdblist", "svc:*") +
                off(*TV_ROWS.filter { it.lang == Lang.FOREIGN }.map { it.id }.toTypedArray())
            Section.ANIME -> off("continue") + on("shows_next", "anime_recent", "anime_watchlist", ANIME_TRENDING, "tx:anime_popular") +
                off("tx:anime_today", "tx:anime_season") +
                on("tx:anime_top", "tx:anime_movies_popular", "tx:anime_movies_top", "anime_recs") +
                off("tx:anime_action", "tx:anime_comedy", "tx:anime_crime", "tx:anime_dark_fantasy", "tx:anime_drama", "tx:anime_epic_fantasy",
                    "tx:anime_family", "tx:anime_fantasy_movies", "tx:anime_horror_movies", "tx:anime_kids", "tx:anime_mystery",
                    "tx:anime_romance_movies", "tx:anime_scifi", "mdblist", "svc:*")
            Section.LIBRARY -> on("fav_movies", "fav_shows", "fav_anime", "fav_collections", "cloud:*", "server:*", "continue", "watchlist_movies", "watchlist_shows") +
                off("shows_next", "shows_recent", "movies_progress", "movies_recent", "recs_movies", "recs_shows",
                    "svc:*", "trakt_lists", "trakt_liked", "tl:*", "mdblist", "lists:mdblist", "lists:punchplay", "lists:wetrakr")
        }
    }

    /** Default rows for each section, in order, with whether each starts shown. */
    private fun defaults(graph: AppGraph, section: Section): List<Pair<String, Boolean>> {
        val offered = offered(graph, section)
        val out = LinkedHashMap<String, Boolean>()
        for ((id, on) in defaultOrder(section)) {
            if (id.endsWith(":*")) offered.filter { it.startsWith(id.dropLast(1)) }.forEach { out.putIfAbsent(it, on) }
            else if (id in offered) out.putIfAbsent(id, on)
        }
        offered.forEach { out.putIfAbsent(it, false) }
        return out.toList()
    }

    /**
     * This section's rows in the user's order, with shown/hidden. Rows ValFlix adds later appear at the
     * end, switched off, so a layout someone set up never changes on its own (favorites, which stay
     * empty until you favorite something, keep their default).
     */
    fun layout(graph: AppGraph, section: Section): List<Pair<String, Boolean>> {
        val defaults = defaults(graph, section)
        val known = defaults.map { it.first }.toSet()
        var raw = graph.prefs.str("rows.${section.key}").split(",").filter { it.isNotBlank() }
            .map { if (it.startsWith("-")) it.drop(1) to false else it to true }
        if (raw.any { isLegacy(it.first) }) {
            raw = migrate(graph, raw)
            save(graph.prefs, section, raw)
            com.adamsbuilds.valflix.core.AppLog.i("rows", "${section.label}: named service rows folded into the generic ones")
        }
        val saved = raw
            .filter { it.first in known }
            .distinctBy { it.first }
        if (saved.isEmpty()) return defaults
        // Favorites and your debrid clouds keep their default (shown), since they only appear once there's something to show.
        return saved + defaults.filter { d -> saved.none { it.first == d.first } }.map { (id, on) -> id to (on && (id in favoriteRows || id.startsWith("cloud:") || id.startsWith("server:"))) }
    }

    fun save(prefs: Prefs, section: Section, rows: List<Pair<String, Boolean>>) {
        prefs.set("rows.${section.key}", rows.joinToString(",") { (id, on) -> if (on) id else "-$id" })
    }

    fun reset(prefs: Prefs, section: Section) = prefs.remove("rows.${section.key}")

    /** Every section back to ValFlix's default rows. */
    fun resetAll(prefs: Prefs) {
        val had = Section.entries.filter { prefs.str("rows.${it.key}").isNotBlank() }.map { it.label }
        Section.entries.forEach { reset(prefs, it) }
        com.adamsbuilds.valflix.core.AppLog.i("rows", "all rows restored to ValFlix's defaults (" +
            (if (had.isEmpty()) "every section was already on its defaults" else "custom layouts dropped: ${had.joinToString()}") + ")")
        UiCache.clear()
        invalidatePersonal()
    }

    /** Loads a section's shown rows in order (empty rows are left out). */
    suspend fun load(graph: AppGraph, section: Section): List<Shelf> = loadEach(graph, section) {}

    private val loggedOrder = java.util.concurrent.ConcurrentHashMap<Section, String>()

    /**
     * The page's rows top to bottom, each with its count or "(empty, hidden)", logged when that picture
     * changes: so a log shows what's at the top of a page and why a row you put there isn't showing.
     */
    private fun logOrder(graph: AppGraph, section: Section, ids: List<String>, done: Array<List<Shelf>?>) {
        val line = ids.indices.joinToString(" · ") { i ->
            val shelves = done[i].orEmpty()
            val count = shelves.sumOf { it.items.size + (it.lists?.size ?: 0) + (it.collections?.size ?: 0) }
            "${i + 1}. ${rowTitle(graph, ids[i], section)} " + if (count == 0) "(empty, hidden)" else "($count)"
        }
        if (loggedOrder.put(section, line) != line) com.adamsbuilds.valflix.core.AppLog.i("rows", "${section.label} order: $line")
    }

    /**
     * Loads a section's shown rows all at once. If they aren't all in after a moment, the page shows with every
     * row in its place, the ones still loading as [Shelf.waiting], and [onUpdate] gets each as it comes: nothing
     * moves, and you can go through the rows meanwhile. A row that was empty last time isn't held a place (it
     * would only show up to go away again); it's put in if it has something now.
     * Returns the full set at the end, and logs how long the slowest rows took.
     */
    suspend fun loadEach(graph: AppGraph, section: Section, onUpdate: (List<Shelf>) -> Unit): List<Shelf> = coroutineScope {
        val ids = layout(graph, section).filter { it.second }.map { it.first }
        val started = System.currentTimeMillis()
        val done = arrayOfNulls<List<Shelf>>(ids.size)
        val failed = java.util.Collections.synchronizedSet(HashSet<String>())
        val took = LongArray(ids.size)
        val lock = Any()
        val empty = emptyRows(graph, section)
        var showing = false
        fun shown(): List<Shelf> = RowPlaces.put(ids, done.toList(), empty) { id -> Shelf(rowTitle(graph, id, section), emptyList(), waiting = true, landscape = id in episodeRows) }
        ids.mapIndexed { i, id ->
            async {
                val t0 = System.currentTimeMillis()
                val rows = runCatching { loadRow(graph, id, section) }.onFailure { failed += id }.getOrDefault(emptyList())
                val update = synchronized(lock) {
                    done[i] = rows
                    took[i] = System.currentTimeMillis() - t0
                    if (showing) shown() else null
                }
                if (update != null) onUpdate(update)
            }
        }.also { rows ->
            val show = launch {
                kotlinx.coroutines.delay(SHOW_MS)
                val update = synchronized(lock) { showing = true; shown() }
                if (update.isNotEmpty()) onUpdate(update)
            }
            rows.forEach { it.await() }
            show.cancel()
        }
        rememberEmpty(graph, section, ids.filterIndexed { i, id -> id !in failed && done[i].orEmpty().none(RowPlaces::filled) } + empty.filter { it in failed })
        logOrder(graph, section, ids, done)
        val total = System.currentTimeMillis() - started
        if (total >= 400) {
            val slowest = ids.indices.sortedByDescending { took[it] }.take(3)
                .joinToString { i -> "${rowTitle(graph, ids[i], section)} %.1f s".format(java.util.Locale.US, took[i] / 1000.0) }
            com.adamsbuilds.valflix.core.AppLog.i("rows", "${section.label}: ${ids.size} rows in %.1f s · slowest: %s".format(java.util.Locale.US, total / 1000.0, slowest))
        }
        shown()
    }

    private const val SHOW_MS = 300L

    private fun emptyRows(graph: AppGraph, section: Section): Set<String> = graph.prefs.str("device.rows_empty.${section.key}").split('|').filter { it.isNotBlank() }.toSet()
    private fun rememberEmpty(graph: AppGraph, section: Section, ids: List<String>) {
        val now = ids.distinct().joinToString("|")
        if (graph.prefs.str("device.rows_empty.${section.key}") != now) graph.prefs.set("device.rows_empty.${section.key}", now)
    }

    /** A row's name. */
    private fun rowTitle(graph: AppGraph, id: String, section: Section): String =
        runCatching { title(graph, id, section) }.getOrNull() ?: id

    /** Keeps the anime (or leaves it out) as [keep] says; null keeps everything. */
    private fun filterFor(graph: AppGraph, keep: Boolean?): (suspend (List<MediaItem>) -> List<MediaItem>)? {
        if (keep == null) return null
        return { items -> AnimeRule.filter(graph.tmdb, items, keep) }
    }

    /** [keep], without movies you can't watch at home yet ([Watchable]). */
    private fun withoutTheaterOnly(graph: AppGraph, keep: (suspend (List<MediaItem>) -> List<MediaItem>)?): (suspend (List<MediaItem>) -> List<MediaItem>) = { items ->
        val out = Watchable.keep(graph, items)
        if (keep == null) out else keep(out)
    }

    /** Keeps a row's cards by original language ([Lang]); a card TMDb gave no language stays in the everyday rows. */
    private fun withLanguage(keep: (suspend (List<MediaItem>) -> List<MediaItem>)?, lang: Lang): (suspend (List<MediaItem>) -> List<MediaItem>)? {
        if (lang == Lang.ANY) return keep
        return { items ->
            val fits = items.filter { val english = it.originalLanguage.isBlank() || it.originalLanguage == "en"; if (lang == Lang.ENGLISH) english else !english }
            if (keep == null) fits else keep(fits)
        }
    }

    /** [keep], without the titles you hid with Hide from Home (browse and recommendation rows). */
    private fun withoutHidden(graph: AppGraph, keep: (suspend (List<MediaItem>) -> List<MediaItem>)?): (suspend (List<MediaItem>) -> List<MediaItem>)? {
        val hidden = graph.prefs.hiddenTitles.toSet()
        if (hidden.isEmpty()) return keep
        return { items ->
            val shown = items.filter { "${it.type.path}:${it.id}" !in hidden }
            if (keep == null) shown else keep(shown)
        }
    }

    /** [keep], narrowed further to the cards whose title fits [match] (when there is one). */
    private fun withTitleMatch(
        keep: (suspend (List<MediaItem>) -> List<MediaItem>)?,
        match: Regex?,
    ): (suspend (List<MediaItem>) -> List<MediaItem>)? {
        if (match == null) return keep
        return { items ->
            val fits = items.filter { match.containsMatchIn(it.title) }
            if (keep == null) fits else keep(fits)
        }
    }

    // ---- Sort By ----

    /** Rows whose order you can change: watchlists, collections, favorites, your lists, debrid clouds. */
    private val sortableRows = setOf("watchlist_movies", "watchlist_shows", "anime_watchlist", "collection_movies", "collection_shows", "anime_collection")

    fun isSortable(id: String): Boolean =
        id in sortableRows || (id in favoriteRows && id != "fav_collections") || id.startsWith("tl:") || id.startsWith("cloud:") || id == "mdblist" ||
            (id.startsWith("svc:") && id.substringAfterLast(':') in sortableRows)

    /** The order picked for a row ("" = its own order). */
    fun sortOf(prefs: com.adamsbuilds.valflix.core.Prefs, rowKey: String): String = prefs.str("rowsort.$rowKey")

    /** The orders a row offers (lists and clouds have no "added" time; clouds no watch history). */
    fun sortOptions(rowKey: String): List<Pair<String, String>> = buildList {
        add("" to "Default order")
        add("title" to "Title (A–Z)")
        if (!rowKey.startsWith("cloud:") && !rowKey.startsWith("tl:") && rowKey != "mdblist") add("added" to "Recently added")
        add("released" to "Release date (newest first)")
        add("rating" to "Rating (highest first)")
        if (!rowKey.startsWith("cloud:")) add("watched" to "Last watched")
    }

    /** A new order for a row: that row loads again in it. */
    fun setSort(prefs: com.adamsbuilds.valflix.core.Prefs, rowKey: String, mode: String) {
        prefs.set("rowsort.$rowKey", mode)
        UiCache.clearPrefix("p:$rowKey@")
        UiCache.clearPrefix("$rowKey@")
        com.adamsbuilds.valflix.core.AppLog.i("rows", "$rowKey: sorted by ${mode.ifBlank { "default order" }}")
        version++
    }

    /**
     * Sorting by title, date or rating needs each title's details, so a row longer than this keeps its own
     * order rather than looking up thousands of titles (sorting by added or last watched has no limit).
     */
    private const val SORT_CAP = 500

    /** [entries] in the row's picked order. Everything is already in hand except titles' details (cached TMDb lookups). */
    private suspend fun sortEntries(graph: AppGraph, rowKey: String, entries: List<RowEntry>): List<RowEntry> {
        val mode = sortOf(graph.prefs, rowKey)
        if (mode.isBlank() || entries.size < 2) return entries
        return when (mode) {
            "added" -> entries.sortedByDescending { it.at }
            "watched" -> {
                val last = HashMap<Pair<MediaType, Int>, Long>()
                listOf(com.adamsbuilds.valflix.accounts.RowKind.MOVIES_RECENT, com.adamsbuilds.valflix.accounts.RowKind.SHOWS_RECENT).forEach { k ->
                    runCatching { graph.personal.load(k) }.getOrDefault(emptyList()).forEach { e ->
                        val ref = e.type to e.tmdbId
                        if (e.at > (last[ref] ?: 0L)) last[ref] = e.at
                    }
                }
                entries.sortedByDescending { last[it.type to it.tmdbId] ?: 0L }
            }
            else -> {
                if (entries.size > SORT_CAP) {
                    com.adamsbuilds.valflix.core.AppLog.i("rows", "$rowKey: ${entries.size} titles, too many to sort by $mode here (kept in its own order)")
                    return entries
                }
                val info = graph.tmdb.basics(entries.map { it.type to it.tmdbId }).associateBy { it.type to it.id }
                sortItemsBy(mode, entries) { e -> info[e.type to e.tmdbId] }
            }
        }
    }

    /** Sorts anything that has a title's details by [mode] (title, released, rating); others keep their order. */
    private fun <T> sortItemsBy(mode: String, list: List<T>, info: (T) -> MediaItem?): List<T> = when (mode) {
        "title" -> list.sortedBy { info(it)?.title?.lowercase()?.removePrefix("the ")?.trim() ?: "\uFFFF" }
        "released" -> list.sortedByDescending { info(it)?.let { i -> i.releaseDate.ifBlank { i.year } }.orEmpty() }
        "rating" -> list.sortedByDescending { info(it)?.rating ?: -1.0 }
        else -> list
    }

    /** A row of cards from entries, which keeps loading as it's scrolled. */
    private suspend fun entryShelf(
        title: String,
        entries: List<RowEntry>,
        loadAll: (suspend () -> List<RowEntry>)?,
        toCards: suspend (List<RowEntry>) -> List<MediaItem>,
        keep: (suspend (List<MediaItem>) -> List<MediaItem>)?,
        landscape: Boolean = false,
        direct: Boolean = false,
        /** How long fetching the row's list took (for the log). */
        listMs: Long = 0L,
        /** The service the row's list came from, to say in the log why it's empty when it refused. */
        service: String? = null,
    ): Shelf {
        val started = System.currentTimeMillis() - listMs
        val pager = EntryPager(entries, loadAll, toCards, keep)
        // A filtered row (anime only, or no anime) looks a little further for its first cards, then fills in as you scroll.
        val t0 = System.currentTimeMillis()
        val first = pager.next(want = if (keep == null) 40 else 24, scanLimit = if (keep == null) 40 else 80, firstBatch = true)
        // Every row's count (and where a slow row's time went: fetching its list, looking up titles, sorting
        // out anime), so a row that doesn't show can be told apart: empty, or its service refused.
        val why = if (first.isEmpty() && service != null) com.adamsbuilds.valflix.core.RateGuard.problemSince(service, started)?.let { " · empty: $service said $it" } else null
        com.adamsbuilds.valflix.core.AppLog.i("rows", "$title: list ${"%.1f".format(java.util.Locale.US, listMs / 1000.0)} s · ${pager.stats}" + (why ?: if (first.isEmpty()) " · empty" else ""))
        return Shelf(title, first, landscape = landscape, direct = direct, feed = RowFeed(first) { pager.next() })
    }

    /** Several personal rows as one (movies and shows together), newest first. */
    private fun merged(lists: List<List<RowEntry>>): List<RowEntry> =
        if (lists.size == 1) lists[0] else lists.flatten().sortedByDescending { it.at }

    private fun cardsFor(graph: AppGraph, id: String): suspend (List<RowEntry>) -> List<MediaItem> =
        if (id in showLevelRows) { es -> toItems(graph, es, stills = false).map { if (it.type == MediaType.TV) it.copy(subtitle = "", progress = null) else it } }
        else { es -> toItems(graph, es) }

    private suspend fun loadRow(graph: AppGraph, id: String, section: Section): List<Shelf> {
        val title = title(graph, id, section)
        val keep = filterFor(graph, animeKeep(graph, section))
        kindsOf(id)?.let { kinds ->
            // Personal rows go stale quickly (you just watched something), so they're cached briefly.
            val key = "p:$id@${section.key}"
            UiCache.get(key, maxAgeMs = 2 * 60_000L)?.let { return it }
            val t0 = System.currentTimeMillis()
            val entries = merged(kinds.map { graph.personal.load(it) })
            if (RowKind.SHOWS_NEXT in kinds || RowKind.CONTINUE in kinds) graph.watch.nextEpisodes(entries)
            if (RowKind.SHOWS_RECENT in kinds || RowKind.MOVIES_RECENT in kinds) graph.watch.recentlyWatched(entries)
            val listMs = System.currentTimeMillis() - t0
            val loadAll = if (kinds.any { it in growingKinds }) suspend { merged(kinds.map { graph.personal.loadAll(it) }) } else null
            val hideable = id in setOf("recs_movies", "recs_shows", "anime_recs")
            val rowKeep = if (hideable) withoutHidden(graph, keep) else keep
            // Sorted (Sort By): the whole row in that order.
            val sorted = isSortable(id) && sortOf(graph.prefs, id).isNotBlank()
            val from = graph.providers.current.name
            val shelf = if (sorted) entryShelf(title, sortEntries(graph, id, loadAll?.invoke() ?: entries), null, cardsFor(graph, id), rowKeep, landscape = id in episodeRows, direct = id in directRows, listMs = listMs, service = from)
            else entryShelf(title, entries, loadAll, cardsFor(graph, id), rowKeep, landscape = id in episodeRows, direct = id in directRows, listMs = listMs, service = from)
            return listOf(shelf.copy(sortKey = id.takeIf { isSortable(it) }, hideable = hideable)).also { UiCache.put(key, it) }
        }
        serviceRow(graph, id)?.let { (tracker, row) ->
            val kinds = kindsOf(row) ?: return emptyList()
            if (!tracker.linked) return emptyList()
            val key = "p:$id@${section.key}"
            UiCache.get(key, maxAgeMs = 2 * 60_000L)?.let { return it }
            val entries = merged(kinds.map { graph.personal.loadFrom(tracker, it) })
            val loadAll = if (kinds.any { it in growingKinds }) suspend { merged(kinds.map { graph.personal.loadAllFrom(tracker, it) }) } else null
            val sorted = isSortable(id) && sortOf(graph.prefs, id).isNotBlank()
            val shelf = if (sorted) entryShelf(title, sortEntries(graph, id, loadAll?.invoke() ?: entries), null, cardsFor(graph, row), keep, landscape = row in episodeRows, direct = row in directRows, service = tracker.name)
            else entryShelf(title, entries, loadAll, cardsFor(graph, row), keep, landscape = row in episodeRows, direct = row in directRows, service = tracker.name)
            return listOf(shelf.copy(sortKey = id.takeIf { isSortable(it) })).also { UiCache.put(key, it) }
        }
        if (id.startsWith("cloud:")) {
            val d = graph.sources.cloud.active().firstOrNull { it.id == id.removePrefix("cloud:") } ?: return emptyList()
            val cards = graph.sources.cloud.catalog(graph.tmdb, d).let { sortItemsBy(sortOf(graph.prefs, id), it) { c -> c } }
            return if (cards.isEmpty()) emptyList() else listOf(Shelf(title, cards, cloud = d.id, sortKey = id))
        }
        if (id.startsWith("server:")) {
            val cards = graph.servers.latest(graph.tmdb, id.removePrefix("server:"))
            return if (cards.isEmpty()) emptyList() else listOf(Shelf(title, cards))
        }
        if (id == "fav_collections") {
            val ids = graph.collectionFavorites.all()
            if (ids.isEmpty()) return emptyList()
            val hits = kotlinx.coroutines.coroutineScope {
                ids.map { cid -> async { runCatching { graph.tmdb.collection(cid) }.getOrNull()?.let { c ->
                    com.adamsbuilds.valflix.tmdb.CollectionHit(c.id, c.name, c.posterPath, c.backdropPath)
                } } }.mapNotNull { it.await() }
            }
            return if (hits.isEmpty()) emptyList() else listOf(Shelf(title, emptyList(), collections = hits))
        }
        if (id in favoriteRows) {
            val favs = graph.favorites.all().filter {
                when (id) {
                    "fav_movies" -> it.type == MediaType.MOVIE && !it.anime
                    "fav_shows" -> it.type == MediaType.TV && !it.anime
                    else -> it.anime
                }
            }
            if (favs.isEmpty()) return emptyList()
            val entries = sortEntries(graph, id, favs.map { RowEntry(it.type, it.id, at = it.at) })
            return listOf(entryShelf(title, entries, null, { es -> toItems(graph, es, stills = false) }, null).copy(sortKey = id))
        }
        if (id.startsWith("lists:")) {
            val service = graph.listService(id.removePrefix("lists:"))?.takeIf { it.linked } ?: return emptyList()
            val key = "p:$id"
            UiCache.get(key, maxAgeMs = 10 * 60_000L)?.let { return it }
            val shelves = listOf(Shelf(title, emptyList(), lists = service.myLists()))
            UiCache.put(key, shelves)
            return shelves
        }
        if (id == "trakt_lists" || id == "trakt_liked") {
            if (!graph.trakt.linked) return emptyList()
            val key = "p:$id"
            UiCache.get(key, maxAgeMs = 10 * 60_000L)?.let { return it }
            val lists = if (id == "trakt_lists") graph.trakt.myLists() else graph.trakt.likedLists()
            val shelves = listOf(Shelf(title, emptyList(), lists = lists))
            UiCache.put(key, shelves)
            return shelves
        }
        if (id.startsWith("tl:")) {
            if (!graph.trakt.linked) return emptyList()
            val key = "p:$id@${section.key}"
            UiCache.get(key, maxAgeMs = 10 * 60_000L)?.let { return it }
            val (user, listId) = id.removePrefix("tl:").split("/", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            val refs = runCatching { graph.trakt.listItems(user, listId) }.getOrDefault(emptyList())
            val entries = sortEntries(graph, id, refs.map { RowEntry(it.first, it.second) })
            val shelf = entryShelf(title, entries, null, { es -> toItems(graph, es, stills = false) }, keep)
            return listOf(shelf.copy(sortKey = id)).also { UiCache.put(key, it) }
        }
        if (id == "mdblist") {
            if (!graph.mdblist.linked) return emptyList()
            val key = "mdblist@${section.key}"
            UiCache.get(key)?.let { return it }
            val shelves = graph.mdblist.shelves().map { (name, refs) ->
                entryShelf(name, sortEntries(graph, id, refs.map { RowEntry(it.first, it.second) }), null, { es -> toItems(graph, es, stills = false) }, keep).copy(sortKey = id)
            }.filter { it.items.isNotEmpty() }
            return shelves.also { UiCache.put(key, it) }
        }
        tmdbRows(graph, section).firstOrNull { it.id == id }?.let { def ->
            val key = "$id@${section.key}"
            UiCache.get(key)?.let { return it }
            def.yearSearch?.let { query ->
                val pager = YearSearchPager(graph.tmdb, query, def.titleMatch, UFC_FIRST_YEAR, title)
                var first = pager.next()
                if (first.size in 1..11) first = first + pager.next()
                val shelf = Shelf(title, first, feed = RowFeed(first) { pager.next() })
                return listOf(shelf).also { UiCache.put(key, it) }
            }
            // Anime's own TMDb rows ask TMDb for anime already; only its trending row needs picking through.
            val rowKeep = when {
                id == ANIME_TRENDING -> filterFor(graph, true)
                section == Section.ANIME -> null
                // Movies only in theaters (or not out yet) belong in In Theaters and Coming Soon alone.
                def.paths.any { "movie/now_playing" in it || "movie/upcoming" in it } -> keep
                else -> withoutTheaterOnly(graph, keep)
            }
            // Movies/TV Shows: TMDb leaves out what it tags anime; the Japanese animation is picked out after.
            val cutTagged = section != Section.ANIME && animeKeep(graph, section) == false
            // English-language rows: TMDb's discover can be asked for them directly; the other lists
            // (popular, trending, in theaters…) can't, so their cards are picked out below.
            val paths = def.paths.map { p ->
                resolve(p) + (if (cutTagged && p.startsWith("discover/")) "&without_keywords=${AnimeRule.KEYWORD}" else "") +
                    (if (def.lang == Lang.ENGLISH && p.startsWith("discover/")) "&with_original_language=en" else "")
            }
            // A row picked out by title (UFC Events, UFC Fight Night) keeps only the cards whose title fits.
            val pageKeep = withoutHidden(graph, withTitleMatch(withLanguage(rowKeep, def.lang), def.titleMatch))
            // Trending Anime keeps only a few cards a page, so it asks for 4 pages of each list at a time.
            val pager = if (id == ANIME_TRENDING) TmdbPager(graph.tmdb, paths, pageKeep, maxPagesPerStep = 2, pagesAtOnce = 4)
            else TmdbPager(graph.tmdb, paths, pageKeep, maxPagesPerStep = if (def.titleMatch != null) 8 else 4)
            var first = pager.next()
            // A row that came up short after filtering gets a second batch straight away.
            if (first.size in 1..11) first = first + pager.next()
            val shelf = Shelf(title, first, def.paths.first(), feed = RowFeed(first) { pager.next() }, hideable = true)
            return listOf(shelf).also { UiCache.put(key, it) }
        }
        return emptyList()
    }

    /** Dates in a path: {today}, the current anime season ({seasonStart}..{seasonEnd}) and {tz}. */
    private fun resolve(path: String): String {
        if ('{' !in path) return path
        val today = java.time.LocalDate.now()
        val seasonStart = today.withDayOfMonth(1).withMonth((today.monthValue - 1) / 3 * 3 + 1)
        val seasonEnd = seasonStart.plusMonths(3).minusDays(1)
        return path.replace("{today}", today.toString())
            .replace("{seasonStart}", seasonStart.toString())
            .replace("{seasonEnd}", seasonEnd.toString())
            .replace("{tz}", java.util.TimeZone.getDefault().id.urlEncodeTz())
    }

    private fun String.urlEncodeTz(): String = java.net.URLEncoder.encode(this, "UTF-8")

    /**
     * Artwork-ready cards, with "S2 E4", a progress bar and that episode's own picture where the row
     * is about an episode.
     */
    private suspend fun toItems(graph: AppGraph, entries: List<RowEntry>, stills: Boolean = true): List<MediaItem> {
        val byKey = entries.associateBy { it.type to it.tmdbId }
        val items = graph.tmdb.basics(entries.map { it.type to it.tmdbId })
        // Each episode's picture (kept on the device with its date), all at once.
        val stillOf: Map<Triple<Int, Int, Int>, String> = if (!stills) emptyMap() else coroutineScope {
            entries.filter { it.type == MediaType.TV && it.season != null && it.episode != null }
                .map { Triple(it.tmdbId, it.season!!, it.episode!!) }.distinct()
                .map { at -> async { runCatching { graph.airDates.of(at.first, at.second, at.third) }.getOrNull()?.still?.let { at to it } } }
                .mapNotNull { it.await() }.toMap()
        }
        if (stills) graph.airDates.save()
        return items.map { item ->
            val e = byKey[item.type to item.id] ?: return@map item
            val episode = item.type == MediaType.TV && e.season != null && e.episode != null
            item.copy(
                subtitle = if (episode) "S${e.season} E${e.episode}" else "",
                progress = e.progress?.let { it / 100f },
                stillPath = if (episode) stillOf[Triple(item.id, e.season!!, e.episode!!)] else null,
            )
        }
    }

    /** Ticks whenever personal rows were dropped, so open pages reload them. */
    var version by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    /** Ticks when a title was hidden with Hide from Home, so open pages take its card out at once (nothing is loaded again). */
    var hiddenVersion by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    fun titleHidden() { hiddenVersion++ }

    /** Open pages load their rows again (a cloud row's cards changed); cached rows come straight back. */
    fun reload() { version++ }

    /** Drops cached personal rows (after something was played, or the account changed). */
    /**
     * After playback ValFlix tells the watch provider and reads your watched state again (a few seconds).
     * A page opening meanwhile waits for that and loads once, instead of loading now and again when it's
     * in (the double load coming back from the player). A page that was already up reloads when it's done.
     */
    @Volatile private var playbackUpdate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    @Volatile private var playbackWaited = false

    fun playbackUpdateStarted() {
        playbackUpdate = kotlinx.coroutines.CompletableDeferred()
        playbackWaited = false
    }

    fun playbackUpdateDone() {
        com.adamsbuilds.valflix.accounts.Trakt.dropNextCache()
        UiCache.clearPrefix("p:")
        val waited = playbackWaited
        playbackUpdate?.complete(Unit)
        playbackUpdate = null
        if (!waited) version++
    }

    /** Before a page loads its rows: waits (up to 8 s) for an update after playback that's under way. */
    suspend fun awaitPlaybackUpdate() {
        val d = playbackUpdate ?: return
        playbackWaited = true
        kotlinx.coroutines.withTimeoutOrNull(8_000L) { d.await() }
    }

    fun invalidatePersonal() {
        com.adamsbuilds.valflix.accounts.Trakt.dropNextCache()
        UiCache.clearPrefix("p:")
        version++
    }

    /** Favorites changed: Library's favorite rows reload. */
    fun invalidateFavorites() {
        version++
    }
}


/** Movies that aren't out yet: a release date after today, or (with no date) a year after this one. */
/**
 * Whether a movie can be watched at home yet (Dec 2026). The browse rows (not In Theaters or Coming Soon,
 * and not Anime) leave out movies that are only in theaters or not out at all. A movie is kept when TMDb
 * lists a digital, disc or TV release that has passed, in any country, or when its first release of any
 * kind is over [GRACE_MONTHS] old (TMDb often never adds digital dates for older or smaller films), or
 * when TMDb has no dates for it at all. Only recent movies are looked up; answers are kept on the device
 * (a movie that's out stays out; one that isn't is asked about again after [RECHECK_MS]).
 */
object Watchable {
    private const val GRACE_MONTHS = 4L
    private const val RECHECK_MS = 12 * 3_600_000L
    private val verdicts = HashMap<Int, Pair<Boolean, Long>>()
    private val logged = HashSet<Int>()
    @Volatile private var loaded = false
    @Volatile private var dirty = false

    suspend fun keep(graph: AppGraph, items: List<MediaItem>): List<MediaItem> {
        val tmdb = graph.tmdb; val dir = graph.prefs.filesDir
        load(dir)
        val today = java.time.LocalDate.now()
        val cutoff = today.minusMonths(GRACE_MONTHS)
        fun recent(m: MediaItem): Boolean {
            if (m.type != MediaType.MOVIE) return false
            val d = runCatching { java.time.LocalDate.parse(m.releaseDate.take(10)) }.getOrNull() ?: return false
            return d.isAfter(cutoff)
        }
        val ask = items.filter { recent(it) && needsAsking(it.id) }.distinctBy { it.id }
        if (ask.isNotEmpty()) coroutineScope {
            ask.map { m -> async { check(tmdb, m.id, today, cutoff) } }.forEach { it.await() }
        }
        if (dirty) save(dir)
        val hidden = mutableListOf<String>()
        val out = items.filter { m ->
            val ok = !recent(m) || synchronized(verdicts) { verdicts[m.id] }?.first != false
            if (!ok && synchronized(logged) { logged.add(m.id) }) hidden += m.title
            ok
        }
        if (hidden.isNotEmpty()) com.adamsbuilds.valflix.core.AppLog.i("rows", "not out at home yet, left to In Theaters/Coming Soon: ${hidden.joinToString()}")
        return out
    }

    /**
     * Whether movie [id] is out at home, by the same rule as the rows (asked of TMDb when not known
     * yet). Null when TMDb didn't answer. Used by the source search: a movie only in theaters gets
     * its CAM, telesync and screener copies.
     */
    suspend fun outAtHome(tmdb: com.adamsbuilds.valflix.tmdb.Tmdb, dir: java.io.File, id: Int): Boolean? {
        if (id <= 0) return null
        load(dir)
        if (needsAsking(id)) {
            val today = java.time.LocalDate.now()
            check(tmdb, id, today, today.minusMonths(GRACE_MONTHS))
            if (dirty) save(dir)
        }
        return synchronized(verdicts) { verdicts[id] }?.first
    }

    private fun needsAsking(id: Int): Boolean {
        val v = synchronized(verdicts) { verdicts[id] } ?: return true
        return !v.first && System.currentTimeMillis() - v.second > RECHECK_MS
    }

    private suspend fun check(tmdb: com.adamsbuilds.valflix.tmdb.Tmdb, id: Int, today: java.time.LocalDate, cutoff: java.time.LocalDate) {
        // No answer from TMDb: the movie stays, and is asked about next time.
        val dates = tmdb.releaseDates(id) ?: return
        val parsed = dates.mapNotNull { (type, d) -> runCatching { type to java.time.LocalDate.parse(d) }.getOrNull() }
        val out = parsed.isEmpty() ||
            parsed.any { (type, d) -> type in 4..6 && !d.isAfter(today) } ||
            !parsed.minOf { it.second }.isAfter(cutoff)
        synchronized(verdicts) { verdicts[id] = out to System.currentTimeMillis() }
        dirty = true
    }

    private fun file(dir: java.io.File) = java.io.File(dir, "watchable.json")

    private suspend fun load(dir: java.io.File) {
        if (loaded) return
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            synchronized(verdicts) {
                if (loaded) return@withContext
                runCatching {
                    val f = file(dir)
                    if (f.exists()) {
                        val o = org.json.JSONObject(f.readText())
                        for (k in o.keys()) o.optJSONArray(k)?.let { a -> k.toIntOrNull()?.let { verdicts[it] = a.optBoolean(0) to a.optLong(1) } }
                    }
                }
                loaded = true
            }
        }
    }

    private suspend fun save(dir: java.io.File) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        dirty = false
        val text = synchronized(verdicts) {
            // Old answers about movies that were already out aren't needed again (they're past the 4 months).
            val old = System.currentTimeMillis() - 200L * 24 * 3_600_000L
            verdicts.entries.removeAll { it.value.second < old }
            val o = org.json.JSONObject()
            verdicts.forEach { (id, v) -> o.put(id.toString(), org.json.JSONArray().put(v.first).put(v.second)) }
            o.toString()
        }
        runCatching { file(dir).writeText(text) }
    }
}
