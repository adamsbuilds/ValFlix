package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.BuildConfig
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.HttpResult
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import org.json.JSONArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Simkl, signed in with Simkl's AUTH V2 device code (the code is entered at simkl.com/pin).
 * Every call carries ValFlix's client id, app name and version as Simkl asks, and calls are paced
 * to Simkl's limits (10 reads and 1 write a second). The library is read in one go and kept for a
 * few minutes, so check marks and rows cost a handful of calls, not one per title.
 * Simkl has no custom lists in its API yet, so it has a watchlist (Plan to Watch) but no lists.
 */
class Simkl(private val prefs: Prefs, private val tmdb: Tmdb) : MetaAccount, DeviceLinkable, WatchTracker, Rater {
    override val id = "simkl"
    override val name = "Simkl"
    private val api = "https://api.simkl.com/"
    private val clientId get() = prefs.simklClientId
    private val reads = Pacer(120)
    private val writes = Pacer(1100)

    override val linked: Boolean get() = prefs.str("simkl.token").isNotBlank()
    override fun unlink() {
        prefs.remove("simkl.token", "simkl.refresh", "simkl.expires")
        signIn.forget()
        library.drop(); playback.drop()
    }

    private val ua = "ValFlix/${BuildConfig.VERSION_NAME}"

    override val needsRelink: Boolean get() = linked && signIn.rejected

    /** Access tokens last 7 days and are renewed a day early; refresh tokens last 180 days and roll on. */
    private val signIn = SignIn(
        prefs, "simkl", "Simkl", "simkl.token", "simkl.refresh", "simkl.expires",
        earlySec = 86400,
        send = { code ->
            Http.postFormOnce(
                "${api}oauth2/token",
                listOf("grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to code),
                mapOf("User-Agent" to ua),
            )
        },
        values = { o ->
            buildMap {
                put("simkl.token", o.optString("access_token"))
                o.str("refresh_token")?.let { put("simkl.refresh", it) }
                put("simkl.expires", System.currentTimeMillis() / 1000 + o.optLong("expires_in", 7 * 86400L))
            }
        },
        onGone = { unlink() },
    )

    /** The IMDb id Simkl has for a TMDb title. Needs no sign-in, only ValFlix's own Client ID. */
    suspend fun imdbFor(isMovie: Boolean, tmdbId: Int): String? {
        val res = Http.get(url("search/id?tmdb=$tmdbId&type=${if (isMovie) "movie" else "show"}"), headers(false))
        val arr = runCatching { org.json.JSONArray(res.body) }.getOrNull() ?: return null
        for (i in 0 until arr.length()) {
            val ids = arr.optJSONObject(i)?.optJSONObject("ids") ?: continue
            ids.optString("imdb").takeIf { it.startsWith("tt") }?.let { return it }
        }
        return null
    }

    /**
     * When each of a show's episodes airs (season to episode -> epoch ms), as Simkl has it: exact times,
     * which TMDb doesn't have. Needs no sign-in, only ValFlix's own Client ID.
     */
    suspend fun airTimes(tmdbId: Int): Map<Pair<Int, Int>, Long>? {
        val found = Http.get(url("search/id?tmdb=$tmdbId&type=show"), headers(false)).arr() ?: return null
        val simklId = (0 until found.length()).firstNotNullOfOrNull { i ->
            val ids = found.optJSONObject(i)?.optJSONObject("ids") ?: return@firstNotNullOfOrNull null
            ids.optInt("simkl").takeIf { it > 0 } ?: ids.optInt("simkl_id").takeIf { it > 0 }
        } ?: return null
        val episodes = Http.get(url("tv/episodes/$simklId"), headers(false)).arr() ?: return null
        val out = HashMap<Pair<Int, Int>, Long>()
        for (i in 0 until episodes.length()) {
            val e = episodes.optJSONObject(i) ?: continue
            if (e.optString("type") == "special") continue
            val season = e.optInt("season", -1).takeIf { it > 0 } ?: continue
            val number = e.optInt("episode", -1).takeIf { it > 0 } ?: continue
            val at = e.optString("date").takeIf { it.isNotBlank() && it != "null" } ?: continue
            runCatching { java.time.OffsetDateTime.parse(at).toInstant().toEpochMilli() }.getOrNull()?.let { out[season to number] = it }
        }
        return out
    }

    /** The address with the parameters Simkl wants on every call. */
    private fun url(path: String): String {
        val sep = if ('?' in path) "&" else "?"
        return "$api$path${sep}client_id=${clientId}&app-name=valflix&app-version=${BuildConfig.VERSION_NAME}"
    }

    private fun headers(auth: Boolean = true): Map<String, String> {
        val h = mutableMapOf("User-Agent" to ua, "Content-Type" to "application/json", "simkl-api-key" to clientId)
        if (auth && linked) h["Authorization"] = "Bearer ${prefs.str("simkl.token")}"
        return h
    }

    private suspend fun get(path: String): HttpResult =
        signIn.call { reads.call { Http.get(url(path), headers(), timeoutSec = 45) } }.also { logFail("GET $path", it) }

    private suspend fun post(path: String, body: JSONObject): HttpResult =
        signIn.call { writes.call { Http.postJson(url(path), body.toString(), headers()) } }.also { logFail("POST $path", it) }

    private fun logFail(what: String, r: HttpResult) {
        if (!r.ok && !r.body.contains("signin_expired")) AppLog.w("simkl", "$what -> HTTP ${r.code} ${r.body.take(160)}")
    }

    // ---- Sign-in ----

    override val codeLinking: Boolean get() = clientId.isNotBlank()

    override suspend fun startDeviceLink(): DeviceCode? {
        if (clientId.isBlank()) return null
        val res = Http.postForm(
            "${api}oauth2/device",
            listOf("client_id" to clientId, "scope" to "media:read media:write"),
            mapOf("User-Agent" to ua),
        )
        val o = res.obj()
        val deviceCode = o?.str("device_code")
        if (o == null || deviceCode == null) { logFail("device code", res); return null }
        val userCode = o.optString("user_code")
        var reason: String? = null
        return DeviceCode(
            userCode = userCode,
            verifyUrl = o.str("verification_uri") ?: "https://simkl.com/pin",
            intervalSec = o.optInt("interval", 5),
            expiresInSec = o.optInt("expires_in", 900),
            qrUrl = completeUrl(o, userCode, "https://simkl.com/pin", CodeStyle.PATH),
            failureReason = { reason },
        ) {
            val r = Http.postForm(
                "${api}oauth2/token",
                listOf("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "client_id" to clientId, "device_code" to deviceCode),
                mapOf("User-Agent" to ua),
            )
            val body = r.obj()
            val error = body?.str("error")
            when {
                r.ok && body?.str("access_token") != null -> { signIn.save(body); PollResult.DONE }
                // Waiting for approval (Simkl never says "denied": the dialog's own timeout ends it).
                error == "authorization_pending" || error == "slow_down" || r.code == -1 || r.code == 429 -> PollResult.PENDING
                error == "expired_token" -> { reason = "The code expired before it was approved. Close this and try again."; PollResult.FAILED }
                r.code == 401 -> { reason = "Simkl rejected ValFlix's app (${error ?: "HTTP 401"})."; PollResult.FAILED }
                else -> PollResult.PENDING
            }
        }
    }

    override suspend fun status(): String? {
        val o = get("users/settings").obj() ?: return null
        return o.optJSONObject("user")?.str("name") ?: o.optJSONObject("account")?.optString("id")
    }

    // ---- The library, read in one go and kept briefly ----

    private class Library(
        val movies: List<JSONObject>,
        /** Shows and anime together (both carry a "show" block). */
        val shows: List<JSONObject>,
    )

    private val library = Cached<Library>(5 * 60_000L)
    private val playback = Cached<List<JSONObject>>(3 * 60_000L)

    private suspend fun lib(): Library? = if (!linked) null else library.get {
        val movies = get("sync/all-items/movies/all").obj()?.optJSONArray("movies")?.objects() ?: return@get null
        val shows = get("sync/all-items/shows/all?extended=full&include_all_episodes=yes&episode_watched_at=yes").obj()
            ?.optJSONArray("shows")?.objects().orEmpty()
        val anime = get("sync/all-items/anime/all?extended=full&include_all_episodes=yes&episode_watched_at=yes").obj()
            ?.optJSONArray("anime")?.objects().orEmpty()
        Library(movies, shows + anime)
    }

    private suspend fun paused(): List<JSONObject> = if (!linked) emptyList() else playback.get {
        get("sync/playback").arr()?.objects()
    }.orEmpty()

    /** Something changed on Simkl: read it again next time. */
    private fun changed() { library.drop(); playback.drop() }

    private fun movieId(o: JSONObject) = tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))
    private fun showId(o: JSONObject) = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids"))

    override suspend fun watchedMovieIds(): Set<Int>? =
        lib()?.movies?.filter { it.optString("status") == "completed" }?.mapNotNull(::movieId)?.toSet()

    override suspend fun playbackProgress(): Map<String, Float>? {
        if (!linked) return null
        val out = HashMap<String, Float>()
        paused().forEach { o ->
            val pct = o.optDouble("progress", 0.0).toFloat()
            when (o.optString("type")) {
                "movie" -> movieId(o)?.let { out["m:$it"] = pct }
                else -> {
                    val show = showId(o) ?: tmdbIdOf(o.optJSONObject("anime")?.optJSONObject("ids"))
                    val ep = o.optJSONObject("episode")
                    if (show != null && ep != null) out["e:$show:${ep.optInt("season")}:${ep.optInt("number")}"] = pct
                }
            }
        }
        return out
    }

    override val listsWatchedShows: Boolean get() = linked

    override suspend fun watchedShows(): Map<Int, Set<String>>? {
        val shows = lib()?.shows ?: return null
        return withContext(Dispatchers.Default) { watchedShowsOf(shows) }
    }

    private fun watchedShowsOf(shows: List<JSONObject>): Map<Int, Set<String>> {
        val out = HashMap<Int, Set<String>>()
        shows.forEach { show ->
            val id = showId(show) ?: tmdbIdOf(show.optJSONObject("anime")?.optJSONObject("ids")) ?: return@forEach
            val eps = HashSet<String>()
            show.optJSONArray("seasons")?.objects()?.forEach { season ->
                val sn = season.optInt("number")
                if (sn > 0) season.optJSONArray("episodes")?.objects()?.forEach { ep ->
                    if (ep.has("watched_at") && !ep.isNull("watched_at")) eps += "$sn:${ep.optInt("number")}"
                }
            }
            if (eps.isNotEmpty()) out[id] = eps
        }
        return out
    }

    override suspend fun showWatchedEpisodes(tmdbId: Int, imdbId: String?): Set<String>? {
        val show = lib()?.shows?.firstOrNull { showId(it) == tmdbId } ?: return if (linked) emptySet() else null
        val out = HashSet<String>()
        show.optJSONArray("seasons")?.objects()?.forEach { season ->
            val sn = season.optInt("number")
            season.optJSONArray("episodes")?.objects()?.forEach { ep ->
                // With episode_watched_at, an episode is listed with the time it was watched.
                if (ep.has("watched_at") && !ep.isNull("watched_at")) out += "$sn:${ep.optInt("number")}"
            }
        }
        // A completed show with no episode detail: everything it has counts as watched.
        if (out.isEmpty() && show.optString("status") == "completed") {
            AiredEpisodes.forMark(tmdb, tmdbId, null).forEach { out += "${it.season}:${it.number}" }
        }
        return out
    }

    // ---- Rows ----

    override val rowKinds = setOf(
        RowKind.CONTINUE, RowKind.SHOWS_NEXT, RowKind.MOVIES_IN_PROGRESS, RowKind.MOVIES_RECENT,
        RowKind.SHOWS_RECENT, RowKind.WATCHLIST_MOVIES, RowKind.WATCHLIST_SHOWS,
    )

    private fun showEntry(o: JSONObject, epField: String): RowEntry? {
        val id = showId(o) ?: return null
        val sxe = parseSxE(o.str(epField))
        return RowEntry(MediaType.TV, id, sxe?.first, sxe?.second, null, timeOf(o, "last_watched_at", "added_to_watchlist_at"))
    }

    private suspend fun pausedEntries(): List<RowEntry> = paused().mapNotNull { o ->
        val pct = o.optDouble("progress", 0.0).toFloat()
        if (pct < 2f || pct > 92f) return@mapNotNull null
        val at = timeOf(o, "paused_at")
        movieId(o)?.let { return@mapNotNull RowEntry(MediaType.MOVIE, it, progress = pct, at = at) }
        val show = showId(o) ?: tmdbIdOf(o.optJSONObject("anime")?.optJSONObject("ids")) ?: return@mapNotNull null
        val ep = o.optJSONObject("episode")
        RowEntry(MediaType.TV, show, ep?.optInt("season"), ep?.optInt("number"), pct, at)
    }

    override suspend fun row(kind: RowKind): List<RowEntry>? {
        val lib = lib() ?: return null
        fun watching() = lib.shows.filter { it.optString("status") == "watching" }.mapNotNull { showEntry(it, "next_to_watch") }.filter { it.season != null }
        return when (kind) {
            RowKind.CONTINUE -> pausedEntries() + watching()
            RowKind.SHOWS_NEXT -> pausedEntries().filter { it.type == MediaType.TV } + watching()
            RowKind.MOVIES_IN_PROGRESS -> pausedEntries().filter { it.type == MediaType.MOVIE }
            RowKind.MOVIES_RECENT -> lib.movies.filter { it.optString("status") == "completed" }.mapNotNull { o ->
                movieId(o)?.let { RowEntry(MediaType.MOVIE, it, at = timeOf(o, "last_watched_at")) }
            }.sortedByDescending { it.at }
            RowKind.SHOWS_RECENT -> lib.shows.filter { it.optString("status") in setOf("watching", "completed") }
                .mapNotNull { showEntry(it, "last_watched") }.sortedByDescending { it.at }
            RowKind.WATCHLIST_MOVIES -> lib.movies.filter { it.optString("status") == "plantowatch" }.mapNotNull { o ->
                movieId(o)?.let { RowEntry(MediaType.MOVIE, it, at = timeOf(o, "added_to_watchlist_at")) }
            }.sortedByDescending { it.at }
            RowKind.WATCHLIST_SHOWS -> lib.shows.filter { it.optString("status") == "plantowatch" }
                .mapNotNull { o -> showId(o)?.let { RowEntry(MediaType.TV, it, at = timeOf(o, "added_to_watchlist_at")) } }
                .sortedByDescending { it.at }
            else -> null
        }
    }

    // ---- Watchlist (Simkl's "Plan to Watch") ----

    override val hasWatchlist = true

    override suspend fun inWatchlist(type: MediaType, tmdbId: Int): Boolean? {
        val lib = lib() ?: return null
        val items = if (type == MediaType.MOVIE) lib.movies else lib.shows
        return items.any { (if (type == MediaType.MOVIE) movieId(it) else showId(it)) == tmdbId && it.optString("status") == "plantowatch" }
    }

    private fun item(type: MediaType, tmdbId: Int): Pair<String, JSONObject> =
        (if (type == MediaType.MOVIE) "movies" else "shows") to JSONObject().put("ids", JSONObject().put("tmdb", tmdbId))

    override suspend fun addToWatchlist(type: MediaType, tmdbId: Int): Boolean {
        val (key, o) = item(type, tmdbId)
        return post("sync/add-to-list", JSONObject().put(key, JSONArray().put(o.put("to", "plantowatch")))).ok.also { changed() }
    }

    override suspend fun rate(type: MediaType, tmdbId: Int, rating: Int?): Boolean =
        post("sync/ratings" + if (rating == null) "/remove" else "", ratingBody(type, tmdbId, rating)).ok

    /** Only something on Plan to Watch is taken off (removing anything else would wipe its history on Simkl). */
    override suspend fun removeFromWatchlist(type: MediaType, tmdbId: Int): Boolean {
        if (inWatchlist(type, tmdbId) != true) return false
        val (key, o) = item(type, tmdbId)
        return post("sync/history/remove", JSONObject().put(key, JSONArray().put(o))).ok.also { changed() }
    }

    // ---- Watched / unwatched / progress ----

    /** A movie, or a show with the episodes given (season by season). */
    private fun historyBody(type: MediaType, tmdbId: Int, episodes: List<Pair<Int, Int>>?): JSONObject {
        val ids = JSONObject().put("tmdb", tmdbId)
        if (type == MediaType.MOVIE) return JSONObject().put("movies", JSONArray().put(JSONObject().put("ids", ids)))
        // Simkl numbers anime by AniDB; this tells it our season/episode numbers are TV-style and to map them.
        val show = JSONObject().put("ids", ids).put("use_tvdb_anime_seasons", true)
        if (episodes != null) {
            val seasons = JSONArray()
            episodes.groupBy { it.first }.toSortedMap().forEach { (s, eps) ->
                seasons.put(JSONObject().put("number", s).put("episodes", JSONArray().apply { eps.forEach { put(JSONObject().put("number", it.second)) } }))
            }
            show.put("seasons", seasons)
        }
        return JSONObject().put("shows", JSONArray().put(show))
    }

    private suspend fun episodesFor(tmdbId: Int, season: Int?, episode: Int?): List<Pair<Int, Int>> =
        if (season != null && episode != null) listOf(season to episode)
        else AiredEpisodes.forMark(tmdb, tmdbId, season).map { it.season to it.number }

    override suspend fun markWatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        val eps = if (type == MediaType.MOVIE) null else episodesFor(tmdbId, season, episode).ifEmpty { return false }
        return post("sync/history", historyBody(type, tmdbId, eps)).ok.also { changed() }
    }

    override suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        // A whole show with no episodes listed takes it off Simkl entirely, which is what "unwatched" means there.
        val eps = if (type == MediaType.MOVIE || season == null) null else episodesFor(tmdbId, season, episode)
        return post("sync/history/remove", historyBody(type, tmdbId, eps)).ok.also { changed() }
    }

    override suspend fun clearPlayback(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) {
        if (!linked) return
        paused().forEach { o ->
            val match = if (type == MediaType.MOVIE) movieId(o) == tmdbId else {
                val ep = o.optJSONObject("episode")
                showId(o) == tmdbId && (season == null || (ep?.optInt("season") == season && ep.optInt("number") == episode))
            }
            if (match) o.optLong("id").takeIf { it > 0 }?.let { id ->
                signIn.call { writes.call { Http.delete(url("sync/playback/$id"), headers()) } }
            }
        }
        changed()
    }

    /**
     * When playback stops: watched (80% or more) goes into history; anything less is saved as a
     * resume point Simkl can show on other devices.
     */
    override suspend fun scrobble(event: WatchEvent): Boolean {
        if (!linked) return false
        val ok = if (event.progressPct >= 80) {
            val eps = if (event.type == MediaType.MOVIE) null else listOfNotNull(event.season?.let { s -> event.episode?.let { s to it } })
            post("sync/history", historyBody(event.type, event.tmdbId, eps)).ok
        } else if (event.progressPct >= 2) {
            val body = JSONObject().put("progress", Math.round(event.progressPct * 100) / 100.0)
            if (event.type == MediaType.MOVIE) body.put("movie", JSONObject().put("ids", JSONObject().put("tmdb", event.tmdbId)))
            else {
                body.put("show", JSONObject().put("ids", JSONObject().put("tmdb", event.tmdbId)).put("use_tvdb_anime_seasons", true))
                body.put("episode", JSONObject().put("season", event.season).put("number", event.episode))
            }
            post("scrobble/pause", body).ok
        } else true
        changed()
        return ok
    }
}
