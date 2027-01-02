package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.BuildConfig
import com.adamsbuilds.valflix.core.RateGuard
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
import kotlinx.coroutines.sync.withLock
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
        prefs.remove("simkl.token", "simkl.refresh", "simkl.expires", "simkl.shows_full_at")
        signIn.forget()
        saved = null; checkedStamp = null; playback.drop()
        runCatching { store.delete() }
    }

    private val ua = "ValFlix/${BuildConfig.VERSION_NAME}"
    /** Simkl asks every request, sign-in ones included, to name the app and its version. */
    private val appParams = "?app-name=valflix&app-version=${BuildConfig.VERSION_NAME}"

    override val needsRelink: Boolean get() = linked && signIn.rejected

    /** Access tokens last 7 days and are renewed a day early; refresh tokens last 180 days and roll on. */
    private val signIn = SignIn(
        prefs, "simkl", "Simkl", "simkl.token", "simkl.refresh", "simkl.expires",
        earlySec = 86400,
        send = { code ->
            Http.postFormOnce(
                "${api}oauth2/token$appParams",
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

    /** Simkl ids found for TMDb ids ("movie:603" -> 53536), kept for the run. */
    private val simklIds = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * Simkl's own id for a TMDb title. Simkl asks apps to use /redirect for this (it's cached on their
     * side and doesn't count against the limits), reading the id from where it points; /search/id is
     * the fallback.
     */
    private suspend fun simklIdFor(isMovie: Boolean, tmdbId: Int): Int? {
        val key = "${if (isMovie) "movie" else "show"}:$tmdbId"
        simklIds[key]?.let { return it }
        val r = Http.getNoRedirect(url("redirect?to=simkl&tmdb=$tmdbId&type=${if (isMovie) "movie" else "show"}"), headers(false))
        val where = r.header("location").orEmpty()
        var id = Regex("/(?:movies|tv|anime)/(\\d+)").find(where)?.groupValues?.get(1)?.toIntOrNull()
        if (id == null) {
            val found = Http.get(url("search/id?tmdb=$tmdbId&type=${if (isMovie) "movie" else "show"}"), headers(false)).arr()
            id = found?.let { arr ->
                (0 until arr.length()).firstNotNullOfOrNull { i ->
                    val ids = arr.optJSONObject(i)?.optJSONObject("ids") ?: return@firstNotNullOfOrNull null
                    ids.optInt("simkl").takeIf { it > 0 } ?: ids.optInt("simkl_id").takeIf { it > 0 }
                }
            }
        }
        if (id != null) simklIds[key] = id
        return id
    }

    // ---- Shows that are one on Simkl and several on TMDb (Monster, The Haunting) ----

    private val splits = SplitShows().also {
        it.load(prefs.str("simkl.split"))
        it.picks = prefs.str("simkl.picks").split(',').mapNotNull(String::toIntOrNull).toSet()
    }

    private fun setPicks(ids: Set<Int>) {
        if (ids == splits.picks) return
        splits.picks = ids
        prefs.set("simkl.picks", ids.sorted().joinToString(","))
    }
    /** TMDb shows whose Simkl record was looked at in this run. */
    private val lookedAt = java.util.Collections.synchronizedSet(HashSet<Int>())

    /**
     * The Simkl show a TMDb one is only part of, or null (nearly every show). Before sending something about a
     * show, its Simkl record is read once per run for Simkl's own list of these.
     */
    private suspend fun splitFor(tmdbId: Int): SplitShows.Show? {
        splits.byTmdb(tmdbId)?.let { return it }
        if (!lookedAt.add(tmdbId)) return null
        runCatching {
            val sid = simklIdFor(false, tmdbId) ?: return@runCatching
            val o = Http.get(url("tv/$sid"), headers(false)).obj() ?: return@runCatching
            if (splits.learn(sid, tmdbIdOf(o.optJSONObject("ids")), o.optJSONObject("ext_ids"))) {
                prefs.set("simkl.split", splits.save())
                AppLog.i("simkl", "show $tmdbId: Simkl's $sid is several shows on TMDb: ${splits.of(sid)?.tmdbIds}")
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        return splits.byTmdb(tmdbId)
    }

    /** The library item of a Simkl show as Simkl has it, not split. */
    private suspend fun whole(simkl: Int): JSONObject? {
        lib() ?: return null
        return saved?.items?.get("shows")?.firstOrNull { simklIdOf(it) == simkl.toString() }
    }

    private fun anyWatched(o: JSONObject?): Boolean = o?.optJSONArray("seasons")?.objects().orEmpty()
        .any { s -> s.optJSONArray("episodes")?.objects().orEmpty().any { it.has("watched_at") && !it.isNull("watched_at") } }

    /** The IMDb id Simkl has for a TMDb title (from its cached title record). Needs no sign-in. */
    suspend fun imdbFor(isMovie: Boolean, tmdbId: Int): String? {
        val sid = simklIdFor(isMovie, tmdbId) ?: return null
        val o = Http.get(url("${if (isMovie) "movies" else "tv"}/$sid"), headers(false)).obj() ?: return null
        return o.optJSONObject("ids")?.optString("imdb")?.takeIf { it.startsWith("tt") }
    }

    /**
     * When each of a show's episodes airs (season to episode -> epoch ms), as Simkl has it: exact times,
     * which TMDb doesn't have. Needs no sign-in, only ValFlix's own Client ID.
     */
    suspend fun airTimes(tmdbId: Int): Map<Pair<Int, Int>, Long>? {
        val simklId = simklIdFor(false, tmdbId) ?: return null
        val episodes = Http.get(url("tv/episodes/$simklId"), headers(false)).arr() ?: return null
        val out = HashMap<Pair<Int, Int>, Long>()
        for (i in 0 until episodes.length()) {
            val e = episodes.optJSONObject(i) ?: continue
            if (e.optString("type") == "special") continue
            val season = e.optInt("season", -1).takeIf { it > 0 } ?: continue
            val number = e.optInt("episode", -1).takeIf { it > 0 } ?: continue
            val at = e.optString("date").takeIf { it.isNotBlank() && it != "null" } ?: continue
            runCatching { java.time.OffsetDateTime.parse(at) }.getOrNull()?.takeIf { !AirTimes.noTimeKnown(it.toInstant(), it.offset) }?.let { out[season to number] = it.toInstant().toEpochMilli() }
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

    /**
     * A write, one a second. Simkl locks a user's history writes for 20 seconds after each scrobble or
     * history change (400 RATE_LIMIT): that's waited out and sent once more, not backed off for minutes.
     */
    private suspend fun post(path: String, body: JSONObject): HttpResult {
        var r = signIn.call { writes.call { Http.postJson(url(path), body.toString(), headers()) } }
        if (r.code == 400 && r.body.contains("RATE_LIMIT")) {
            AppLog.i("simkl", "POST $path: Simkl's 20-second write lock, sending again in 21 s")
            kotlinx.coroutines.delay(21_000)
            r = signIn.call { writes.call { Http.postJson(url(path), body.toString(), headers()) } }
        }
        return r.also { logFail("POST $path", it) }
    }

    private fun logFail(what: String, r: HttpResult) {
        if (r.ok || r.body.contains("signin_expired")) return
        // Simkl refusing ValFlix's app id: never the user's sign-in, so nothing is unlinked.
        if (r.code == 412) AppLog.w("simkl", "IMPORTANT: Simkl refused ValFlix's app id on $what (HTTP 412 ${r.body.take(160)}). The sign-in is kept.")
        else AppLog.w("simkl", "$what -> HTTP ${r.code} ${r.body.take(160)}")
    }

    // ---- Sign-in ----

    override val codeLinking: Boolean get() = clientId.isNotBlank()

    override suspend fun startDeviceLink(): DeviceCode? {
        if (clientId.isBlank()) return null
        val res = Http.postForm(
            "${api}oauth2/device$appParams",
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
                "${api}oauth2/token$appParams",
                listOf("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "client_id" to clientId, "device_code" to deviceCode),
                mapOf("User-Agent" to ua),
            )
            val body = r.obj()
            val error = body?.str("error")
            when {
                r.ok && body?.str("access_token") != null -> { signIn.save(body); PollResult.DONE }
                // Waiting for approval (Simkl never says "denied": the dialog's own timeout ends it).
                error == "slow_down" || (r.code == 429 && !RateGuard.ownPause(r)) -> PollResult.SLOW_DOWN
                r.code == 429 -> PollResult.PENDING
                error == "authorization_pending" || r.code == -1 -> PollResult.PENDING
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

    // ---- The library: read in full once, then only what changed ----

    private class Library(
        val movies: List<JSONObject>,
        /** Shows and anime together (both carry a "show" block). */
        val shows: List<JSONObject>,
    )

    /**
     * Simkl's rules (it suspends apps that break them): ask /sync/activities before reading the
     * library, read nothing when it says nothing changed, and after the first full read ask only for
     * what changed since then (date_from). One request at a time. The library is kept on the device, so
     * restarting ValFlix doesn't read it all again.
     *
     * Asked at most every 15 minutes (Simkl's own advice for TV and phone apps): a free account has 500
     * requests a day, shared by every device and every app linked to it. A change made in ValFlix asks
     * again straight away; one made elsewhere (the website, another app) shows within 15 minutes.
     */
    private val activity = ChangeStamp(15 * 60_000L) stamp@{
        if (!linked) return@stamp null
        get("sync/activities").takeIf { it.ok }?.body
    }

    override fun freshen() = activity.drop()

    override suspend fun activityStamp(): String? =
        activity.current()?.let { runCatching { JSONObject(it).str("all") }.getOrNull() ?: it }

    /**
     * The saved library: per type ("movies", "shows", "anime") its items, the list times they're from
     * ([stamps]: Plan to Watch, Watching, Completed, On Hold, Dropped), when something was last taken off
     * ([removed]), and the time to ask for changes from next ([since]).
     */
    private class Saved(
        val items: MutableMap<String, List<JSONObject>>,
        val stamps: MutableMap<String, String>,
        val removed: MutableMap<String, String>,
        val since: MutableMap<String, String>,
    )

    /**
     * What a type's lists look like in Simkl's activities: the times of its watchlists. Not its "all",
     * which also moves on resume points and ratings (neither is in the library), and never Simkl's
     * overall "all" in its place: for a type you haven't used Simkl says null, and falling back to the
     * overall time made every change anywhere read movies, shows and anime again (3 requests, not 1).
     */
    private fun listsStamp(a: JSONObject?): String =
        listOf("plantowatch", "watching", "completed", "hold", "dropped").joinToString("|") { a?.str(it) ?: "-" }

    private val libLock = kotlinx.coroutines.sync.Mutex()
    /** Types to read in full on the next look ("movies", "shows", "anime"): ValFlix just took something off them. */
    private val forceFull = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var saved: Saved? = null
    @Volatile private var checkedStamp: String? = null
    private val store get() = java.io.File(prefs.filesDir, "simkl_library.json")

    private val types = listOf("movies" to "movies", "shows" to "tv_shows", "anime" to "anime")

    private fun query(type: String) =
        if (type == "movies") "" else "&extended=full&include_all_episodes=yes&episode_watched_at=yes"

    private fun loadSaved(): Saved? = runCatching {
        if (!store.exists()) return null
        val o = JSONObject(store.readText())
        val items = HashMap<String, List<JSONObject>>()
        val stamps = HashMap<String, String>()
        val removed = HashMap<String, String>()
        val since = HashMap<String, String>()
        types.forEach { (t, _) ->
            items[t] = o.optJSONArray(t)?.objects().orEmpty()
            o.optJSONObject("stamps")?.str(t)?.let { stamps[t] = it }
            o.optJSONObject("removed")?.str(t)?.let { removed[t] = it }
            // Saved by an earlier version: its stamp was the time to ask from.
            (o.optJSONObject("since")?.str(t) ?: stamps[t]?.takeIf { '|' !in it })?.let { since[t] = it }
        }
        Saved(items, stamps, removed, since)
    }.getOrNull()

    private fun writeSaved(sv: Saved) {
        runCatching {
            val o = JSONObject()
            types.forEach { (t, _) -> o.put(t, JSONArray().apply { sv.items[t].orEmpty().forEach { put(it) } }) }
            o.put("stamps", JSONObject().apply { sv.stamps.forEach { (k, v) -> put(k, v) } })
            o.put("removed", JSONObject().apply { sv.removed.forEach { (k, v) -> put(k, v) } })
            o.put("since", JSONObject().apply { sv.since.forEach { (k, v) -> put(k, v) } })
            val tmp = java.io.File(store.path + ".tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(store)
        }.onFailure { AppLog.w("simkl", "couldn't save the library: ${it.message}") }
    }

    /** Simkl's own id of a library item (movie, show or anime), to merge changes into what's saved. */
    private fun simklIdOf(o: JSONObject): String? {
        val ids = (o.optJSONObject("movie") ?: o.optJSONObject("show") ?: o.optJSONObject("anime"))?.optJSONObject("ids") ?: return null
        return ids.str("simkl") ?: ids.str("simkl_id")
    }

    /** One type's items: everything ([since] null), or only what changed since then. Null when Simkl didn't answer. */
    private suspend fun pull(type: String, since: String?): List<JSONObject>? {
        val params = listOfNotNull(
            since?.let { "date_from=${java.net.URLEncoder.encode(it, "UTF-8")}" },
            query(type).removePrefix("&").ifBlank { null },
        )
        val r = get("sync/all-items/$type/all" + if (params.isEmpty()) "" else "?" + params.joinToString("&"))
        if (!r.ok) return null
        // An empty library (or no change) can come back as "null" or {}.
        if (r.body.isBlank() || r.body.trim() == "null") return emptyList()
        val o = r.obj() ?: return null
        return o.optJSONArray(if (type == "shows") "shows" else type)?.objects().orEmpty()
    }

    private suspend fun lib(): Library? {
        if (!linked) return null
        return libLock.withLock {
            val sv = saved ?: loadSaved()?.also { saved = it }
            // Shows and anime read in full twice a day anyway: Simkl's next episode for a show you're caught
            // up on changes when a new one airs, but your activity times don't, so it was never read again.
            if (sv != null && System.currentTimeMillis() - prefs.long("simkl.shows_full_at") > 12 * 3_600_000L) forceFull += listOf("shows", "anime")
            val actBody = activity.current()
            // Simkl didn't answer: keep what's saved.
            if (actBody == null) return@withLock sv?.let { asLibrary(it) }
            if (sv != null && actBody == checkedStamp && forceFull.isEmpty()) return@withLock asLibrary(sv)
            val act = runCatching { JSONObject(actBody) }.getOrNull() ?: return@withLock sv?.let { asLibrary(it) }
            val next = sv ?: Saved(HashMap(), HashMap(), HashMap(), HashMap())
            var complete = true
            val read = mutableListOf<String>()
            for ((t, actKey) in types) {
                val a = act.optJSONObject(actKey)
                val lists = listsStamp(a)
                val removedAt = a?.str("removed_from_list").orEmpty()
                val had = sv != null && next.items.containsKey(t) && next.stamps[t] != null
                // Something ValFlix took off just now: read in full whatever Simkl's times say (they don't
                // always move straight away, and a reading of only what's new never shows what went).
                val forced = t in forceFull
                if (!forced && had && next.stamps[t] == lists && next.removed[t].orEmpty() == removedAt) continue
                // A type never used on Simkl (all its times null): nothing to read.
                if (!forced && lists == listsStamp(null) && removedAt.isEmpty()) {
                    next.items[t] = emptyList(); next.stamps[t] = lists; next.removed[t] = ""
                    continue
                }
                // Something was taken off the library, or nothing's saved yet: read this type in full.
                val full = forced || !had || removedAt != next.removed[t].orEmpty() || next.since[t] == null
                val got = pull(t, if (full) null else next.since[t])
                read += if (full) "$t in full" else t
                if (got == null) { complete = false; continue }
                forceFull.remove(t)
                if (full && t == "shows") prefs.setNow(mapOf("simkl.shows_full_at" to System.currentTimeMillis()))
                if (full) next.items[t] = got
                else if (got.isNotEmpty()) {
                    val byId = LinkedHashMap<String, JSONObject>()
                    next.items[t].orEmpty().forEach { o -> byId[simklIdOf(o) ?: o.toString()] = o }
                    got.forEach { o -> byId[simklIdOf(o) ?: o.toString()] = o }
                    next.items[t] = byId.values.toList()
                }
                next.stamps[t] = lists
                next.removed[t] = removedAt
                (a?.str("all") ?: act.str("all"))?.let { next.since[t] = it }
            }
            saved = next
            if (read.isNotEmpty() || sv == null) {
                writeSaved(next)
                AppLog.i("simkl", "library: ${if (sv == null) "first read" else "read what changed"}: ${read.joinToString().ifEmpty { "nothing on Simkl yet" }}" +
                    if (complete) "" else " (some didn't answer)")
            }
            if (complete) checkedStamp = actBody
            asLibrary(next)
        }
    }

    private fun asLibrary(sv: Saved) = Library(sv.items["movies"].orEmpty(), sv.items["shows"].orEmpty().flatMap(splits::split) + sv.items["anime"].orEmpty())

    /**
     * Resume points: read again only when Simkl's playback times changed. The stamp is taken from the
     * activities already asked (no request of its own), so after a change ValFlix made it's checked at
     * once, and resume points are only read again if Simkl says they moved (a mark or a watchlist edit
     * usually doesn't move them: no extra request).
     */
    private val playback = Cached<List<JSONObject>>(3 * 60_000L, ChangeStamp(0L) stamp@{
        val body = activity.current() ?: return@stamp null
        val act = runCatching { JSONObject(body) }.getOrNull() ?: return@stamp null
        types.joinToString("|") { (_, k) -> act.optJSONObject(k)?.str("playback") ?: "-" }
    })

    private suspend fun paused(): List<JSONObject> = if (!linked) emptyList() else playback.get {
        get("sync/playback").arr()?.objects()
    }.orEmpty().mapNotNull(splits::resume)

    /**
     * Something changed on Simkl (ValFlix just wrote to it): ask its activities again next time, and let
     * them say whether the resume points moved before reading those again.
     */
    private fun changed() { checkedStamp = null; activity.drop(); playback.recheck() }

    private fun movieId(o: JSONObject) = tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))
    private fun showId(o: JSONObject) = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids"))

    /**
     * An anime film: Simkl files it with the anime (as a one-episode entry) and its TMDb id is a film's. Read as
     * a show it came out as whatever show has that id (Spirited Away, film 129, showed up as the show Soccer
     * Aid; Akira, film 149, as Journal Editorial Report), and un-watching that "show" did nothing.
     */
    private fun isAnimeFilm(o: JSONObject) =
        o.optJSONObject("show")?.optString("type") == "movie" || o.optString("anime_type") == "movie"

    /** An anime film's TMDb id (a film's), or null when [o] isn't one. */
    private fun animeFilmId(o: JSONObject): Int? =
        if (isAnimeFilm(o)) showId(o) ?: tmdbIdOf(o.optJSONObject("anime")?.optJSONObject("ids")) else null

    override suspend fun watchedMovieIds(): Set<Int>? {
        val l = lib() ?: return null
        return (l.movies.filter { it.optString("status") == "completed" }.mapNotNull(::movieId) +
            l.shows.filter { isAnimeFilm(it) && it.optString("status") == "completed" }
                .mapNotNull { showId(it) ?: tmdbIdOf(it.optJSONObject("anime")?.optJSONObject("ids")) }).toSet()
    }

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

    override suspend fun lastWatched(): Map<Int, Long> {
        val shows = lib()?.shows ?: return emptyMap()
        return shows.mapNotNull { o ->
            val id = showId(o) ?: tmdbIdOf(o.optJSONObject("anime")?.optJSONObject("ids")) ?: return@mapNotNull null
            isoToMs(o.optString("last_watched_at")).takeIf { it > 0 }?.let { id to it }
        }.toMap()
    }

    private fun watchedShowsOf(shows: List<JSONObject>): Map<Int, Set<String>> {
        val out = HashMap<Int, Set<String>>()
        shows.forEach { show ->
            if (isAnimeFilm(show)) return@forEach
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

    // ---- Sync watch providers ----

    override val canSync: Boolean get() = linked

    /**
     * From the library already kept here (no extra requests beyond keeping it current), with times. Anime
     * counts as what Simkl has (anime sent to Simkl is filed there as anime: left out, it looked missing on
     * every check), but is never copied from Simkl: it numbers anime episodes its own way (AniDB), not TMDb's
     * seasons, so copying them elsewhere could mark the wrong episodes.
     */
    override suspend fun syncRead(): SyncData? {
        lib() ?: return null
        val sv = saved ?: return null
        val movies = HashMap<Int, Long>()
        sv.items["movies"].orEmpty().filter { it.optString("status") == "completed" }.forEach { o ->
            movieId(o)?.let { movies[it] = isoToMs(o.optString("last_watched_at")) }
        }
        val episodes = HashMap<Int, Map<String, Long>>()
        val anime = HashSet<Int>()
        (sv.items["shows"].orEmpty().flatMap(splits::split).map { it to false } + sv.items["anime"].orEmpty().map { it to true }).forEach { (show, isAnime) ->
            val id = showId(show) ?: tmdbIdOf(show.optJSONObject("anime")?.optJSONObject("ids")) ?: return@forEach
            if (isAnime) {
                anime += id
                // An anime film is filed as anime too: it's a film, so it counts (and copies) like any other.
                if (isAnimeFilm(show)) {
                    if (show.optString("status") == "completed") movies[id] = isoToMs(show.optString("last_watched_at"))
                    return@forEach
                }
            }
            val eps = HashMap<String, Long>()
            show.optJSONArray("seasons")?.objects()?.forEach { season ->
                val sn = season.optInt("number")
                if (sn > 0) season.optJSONArray("episodes")?.objects()?.forEach { ep ->
                    if (ep.has("watched_at") && !ep.isNull("watched_at")) eps["$sn:${ep.optInt("number")}"] = isoToMs(ep.optString("watched_at"))
                }
            }
            if (eps.isNotEmpty()) episodes[id] = eps
        }
        val resume = HashMap<String, Pair<Float, Long>>()
        paused().forEach { o ->
            val pct = o.optDouble("progress", 0.0).toFloat()
            val at = isoToMs(o.optString("paused_at"))
            when (o.optString("type")) {
                "movie" -> movieId(o)?.let { resume["m:$it"] = pct to at }
                else -> {
                    val show = showId(o) ?: return@forEach
                    val ep = o.optJSONObject("episode") ?: return@forEach
                    resume["e:$show:${ep.optInt("season")}:${ep.optInt("number")}"] = pct to at
                }
            }
        }
        return SyncData(movies, episodes, resume, noCopy = anime)
    }

    override suspend fun syncAdd(movies: Map<Int, Long>, episodes: Map<Int, Map<String, Long>>, done: (Int) -> Unit): Boolean {
        if (!linked) return false
        var sent = 0
        // Shows that are part of one on Simkl go in under that one's numbers, on their own.
        val parts = episodes.mapNotNull { (id, eps) -> splits.byTmdb(id)?.let { Triple(it, id, eps) } }
        val batches = historyBatches(movies, episodes - parts.map { it.second }.toSet(), 500, { o, at -> if (at > 0) o.put("watched_at", msToIso(at)) }) {
            // Our season/episode numbers are TMDb's (TV-style): Simkl maps them for anime.
            it.put("use_tvdb_anime_seasons", true)
        } + parts.mapNotNull { (show, id, eps) ->
            val times = eps.entries.associate { (k, at) -> k.split(':').let { (it[0].toIntOrNull() ?: 0) to (it.getOrNull(1)?.toIntOrNull() ?: 0) } to (if (at > 0) msToIso(at) else null) }
            splits.body(show, id, times)?.let { JSONObject().put("shows", JSONArray().put(it)) to eps.size }
        }
        try {
            for ((body, n) in batches) {
                val r = post("sync/history", body)
                if (!r.ok) { AppLog.w("simkl", "sync: POST sync/history -> HTTP ${r.code} ${r.body.take(160)}"); return false }
                // A title Simkl can't match is skipped by Simkl; the rest of the batch still went in.
                val nf = r.obj()?.optJSONObject("not_found")
                val missed = nf?.keys()?.asSequence()?.sumOf { nf.optJSONArray(it)?.length() ?: 0 } ?: 0
                if (missed > 0) AppLog.i("simkl", "sync: $missed of $n not matched by Simkl")
                sent += n; done(sent)
            }
        } finally { changed() }
        return true
    }

    override fun syncRequests(movies: Int, episodes: Map<Int, Map<String, Long>>): Int {
        val (parts, rest) = episodes.entries.partition { splits.byTmdb(it.key) != null }
        return (movies + rest.sumOf { it.value.size } + 499) / 500 + parts.size
    }

    override suspend fun showWatchedEpisodes(tmdbId: Int, imdbId: String?): Set<String>? {
        val show = lib()?.shows?.firstOrNull { showId(it) == tmdbId && !isAnimeFilm(it) } ?: return if (linked) emptySet() else null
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
        // Anime films sit with the anime but are films: as a show they came out as whatever show has that id.
        if (isAnimeFilm(o)) return null
        val id = showId(o) ?: return null
        val sxe = parseSxE(o.str(epField))
        return RowEntry(MediaType.TV, id, sxe?.first, sxe?.second, null, timeOf(o, "last_watched_at", "added_to_watchlist_at"))
    }

    private suspend fun pausedEntries(): List<RowEntry> = paused().mapNotNull { o ->
        val pct = o.optDouble("progress", 0.0).toFloat()
        if (pct < 2f || pct > 92f) return@mapNotNull null
        val at = timeOf(o, "paused_at")
        (movieId(o) ?: animeFilmId(o))?.let { return@mapNotNull RowEntry(MediaType.MOVIE, it, progress = pct, at = at) }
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
            RowKind.MOVIES_RECENT -> (lib.movies + lib.shows.filter(::isAnimeFilm)).filter { it.optString("status") == "completed" }.mapNotNull { o ->
                (movieId(o) ?: animeFilmId(o))?.let { RowEntry(MediaType.MOVIE, it, at = timeOf(o, "last_watched_at")) }
            }.sortedByDescending { it.at }
            RowKind.SHOWS_RECENT -> lib.shows.filter { it.optString("status") in setOf("watching", "completed") }
                .mapNotNull { showEntry(it, "last_watched") }.sortedByDescending { it.at }
            RowKind.WATCHLIST_MOVIES -> (lib.movies + lib.shows.filter(::isAnimeFilm)).filter { it.optString("status") == "plantowatch" }.mapNotNull { o ->
                (movieId(o) ?: animeFilmId(o))?.let { RowEntry(MediaType.MOVIE, it, at = timeOf(o, "added_to_watchlist_at")) }
            }.sortedByDescending { it.at }
            RowKind.WATCHLIST_SHOWS -> lib.shows.filter { it.optString("status") == "plantowatch" }
                .mapNotNull { o -> if (isAnimeFilm(o)) null else showId(o)?.let { RowEntry(MediaType.TV, it, at = timeOf(o, "added_to_watchlist_at")) } }
                .sortedByDescending { it.at }
            else -> null
        }
    }

    // ---- Watchlist (Simkl's "Plan to Watch") ----

    override val hasWatchlist = true

    override suspend fun inWatchlist(type: MediaType, tmdbId: Int): Boolean? {
        val lib = lib() ?: return null
        val items = if (type == MediaType.MOVIE) lib.movies + lib.shows.filter(::isAnimeFilm) else lib.shows.filterNot(::isAnimeFilm)
        return items.any { (if (type == MediaType.MOVIE) movieId(it) ?: animeFilmId(it) else showId(it)) == tmdbId && it.optString("status") == "plantowatch" }
    }

    private suspend fun item(type: MediaType, tmdbId: Int): Pair<String, JSONObject> =
        (if (type == MediaType.MOVIE) "movies" else "shows") to JSONObject().put("ids", idsFor(type, tmdbId))

    /**
     * The ids to send Simkl for a title: its own Simkl id as well as the TMDb one. A TMDb number alone
     * can be a movie or a show on Simkl ("for TV, specify type", its docs say), so a show could be
     * matched to a movie with the same number, or not at all. The Simkl id comes from /redirect, which
     * doesn't count against the daily allowance.
     */
    private suspend fun idsFor(type: MediaType, tmdbId: Int): JSONObject {
        if (type == MediaType.TV) splitFor(tmdbId)?.let { return JSONObject().put("simkl", it.simkl) }
        val ids = JSONObject().put("tmdb", tmdbId)
        runCatching { simklIdFor(type == MediaType.MOVIE, tmdbId) }.getOrNull()?.let { ids.put("simkl", it) }
        return ids
    }

    /**
     * Whether Simkl took a write. It answers 201 even when it couldn't match the title (listed under
     * "not_found"), so that's checked and logged: a mark that "didn't stick" shows up in the log.
     */
    private fun took(what: String, r: HttpResult, removing: Boolean = false): Boolean {
        if (!r.ok) return false
        val o = r.obj() ?: return true
        val nf = o.optJSONObject("not_found")
        val missed = nf?.keys()?.asSequence()?.sumOf { nf.optJSONArray(it)?.length() ?: 0 } ?: 0
        // Taking off something Simkl doesn't have (already gone): that's done, not an error.
        if (removing && missed > 0) {
            AppLog.i("simkl", "$what: Simkl didn't have it (already off)")
            return true
        }
        val added = o.optJSONObject("added")
        val kinds = added?.optJSONArray("statuses")?.objects()?.mapNotNull { it.optJSONObject("response")?.let { x -> listOfNotNull(x.str("simkl_type"), x.str("status")).joinToString(" ") } }.orEmpty()
        if (missed > 0) {
            AppLog.w("simkl", "$what: Simkl didn't find it (${nf.toString().take(200)})")
            return false
        }
        AppLog.i("simkl", "$what: done" + (added?.let { a ->
            listOf("movies", "shows", "episodes").mapNotNull { k -> a.optInt(k, 0).takeIf { it > 0 }?.let { "$it $k" } }.joinToString(prefix = " · ").takeIf { it != " · " }.orEmpty()
        } ?: "") + if (kinds.isNotEmpty()) " · as ${kinds.distinct().joinToString()}" else "")
        return true
    }

    override suspend fun addToWatchlist(type: MediaType, tmdbId: Int): Boolean {
        // Part of a bigger show on Simkl: that whole show goes on Plan to Watch there, and which story it was is kept here.
        val split = if (type == MediaType.TV) splitFor(tmdbId) else null
        if (split != null) {
            val there = whole(split.simkl)
            val status = there?.optString("status").orEmpty()
            // On Plan to Watch for another story already, or started (adding it would take it off Watching): only kept here.
            if (status == "plantowatch" || (anyWatched(there) && status != "dropped")) {
                setPicks(splits.picks + tmdbId)
                AppLog.i("simkl", "add show $tmdbId to Plan to Watch: kept on this device, it's part of Simkl's ${split.simkl} ($status)")
                changed()
                return true
            }
            if (anyWatched(there)) return false
        }
        val (key, o) = item(type, tmdbId)
        return took("add $key $tmdbId to Plan to Watch", post("sync/add-to-list", JSONObject().put(key, JSONArray().put(o.put("to", "plantowatch"))))).also { ok ->
            if (ok && split != null) setPicks(splits.picks - split.tmdbIds.toSet() + tmdbId)
            changed()
        }
    }

    // ---- Drop: Simkl's Dropped status for shows (anime too). Un-dropping a movie would have to pick
    // another status for it (Plan to Watch or Completed), so a movie is kept on the device instead. ----

    override suspend fun droppedKeys(): Set<String>? {
        if (!linked) return null
        val l = lib() ?: return null
        return (l.movies.filter { it.optString("status") == "dropped" }.mapNotNull(::movieId).map { "m:$it" } +
            l.shows.filter { it.optString("status") == "dropped" && !isAnimeFilm(it) }.mapNotNull { showId(it) ?: tmdbIdOf(it.optJSONObject("anime")?.optJSONObject("ids")) }
                .map { "t:$it" }).toSet()
    }

    override suspend fun setDropped(type: MediaType, tmdbId: Int, dropped: Boolean): Boolean? {
        if (type != MediaType.TV) return null
        if (!linked) return false
        val (key, o) = item(type, tmdbId)
        val to = if (dropped) "dropped" else "watching"
        // Part of a bigger show on Simkl: dropping it there would drop the others too, so it's kept on this device.
        // One that was dropped on Simkl as a whole is picked up again as a whole.
        splitFor(tmdbId)?.let { s -> if (dropped || whole(s.simkl)?.optString("status") != "dropped") return null }
        return took("move $key $tmdbId to ${if (dropped) "Dropped" else "Watching"}", post("sync/add-to-list", JSONObject().put(key, JSONArray().put(o.put("to", to)))))
            .also { forceFull += listOf("shows", "anime"); changed() }
    }

    override suspend fun rate(type: MediaType, tmdbId: Int, rating: Int?): Boolean =
        post("sync/ratings" + if (rating == null) "/remove" else "", ratingBody(type, tmdbId, rating)).ok

    /** Only something on Plan to Watch is taken off (removing anything else would wipe its history on Simkl). */
    override suspend fun removeFromWatchlist(type: MediaType, tmdbId: Int): Boolean {
        if (inWatchlist(type, tmdbId) != true) return false
        val (key, o) = item(type, tmdbId)
        if (type == MediaType.TV) splitFor(tmdbId)?.let { s ->
            val ids = s.tmdbIds.toSet()
            val there = whole(s.simkl)
            // Its other stories still on your watchlist stay, so Simkl's show does too. One that was only kept here just goes.
            val others = lib()?.shows.orEmpty().filter { it.optString("status") == "plantowatch" }.mapNotNull(::showId).filter { it in ids && it != tmdbId }
            if (others.isNotEmpty() || there?.optString("status") != "plantowatch") {
                setPicks(splits.picks - ids + others)
                AppLog.i("simkl", "take show $tmdbId off Plan to Watch: on this device, it's part of Simkl's ${s.simkl} (still there: $others)")
                changed()
                return true
            }
            setPicks(splits.picks - ids)
            // Taking a show off wipes its history: with other parts of it watched, it's moved to Watching instead.
            if (anyWatched(there)) {
                return took("take show $tmdbId off Plan to Watch (part of ${s.simkl}, others watched)", post("sync/add-to-list", JSONObject().put(key, JSONArray().put(o.put("to", "watching")))))
                    .also { forceFull += "shows"; changed() }
            }
        }
        return took("take $key $tmdbId off Plan to Watch", post("sync/history/remove", JSONObject().put(key, JSONArray().put(o))), removing = true).also {
            if (it) forceFull += if (key == "movies") listOf("movies") else listOf("shows", "anime")
            changed()
        }
    }

    // ---- Watched / unwatched / progress ----

    /** A movie, or a show with the episodes given (season by season). */
    private suspend fun historyBody(type: MediaType, tmdbId: Int, episodes: List<Pair<Int, Int>>?): JSONObject {
        if (type == MediaType.TV && episodes != null) splitFor(tmdbId)?.let { s ->
            // Never without episodes: named alone, the whole show would be meant.
            val show = splits.body(s, tmdbId, episodes.associateWith { null }) ?: error("no episode of show $tmdbId is in Simkl's ${s.simkl}")
            return JSONObject().put("shows", JSONArray().put(show))
        }
        val ids = idsFor(type, tmdbId)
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
        val what = "mark ${if (type == MediaType.MOVIE) "movie" else "show"} $tmdbId watched" + (eps?.let { " (${it.size} episode${if (it.size == 1) "" else "s"})" } ?: "")
        return took(what, post("sync/history", historyBody(type, tmdbId, eps))).also { ok ->
            // Started: off the watchlist, as Simkl does itself.
            if (ok && type == MediaType.TV) setPicks(splits.picks - tmdbId)
            changed()
        }
    }

    override suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        // A whole show with no episodes listed takes it off Simkl entirely, which is what "unwatched" means there.
        // (Except one that's only part of a show there: its own episodes, or the others would go too.)
        val part = type == MediaType.TV && splitFor(tmdbId) != null
        val eps = if (type == MediaType.MOVIE || (season == null && !part)) null else episodesFor(tmdbId, season, episode)
        if (part && eps.isNullOrEmpty()) return false
        val what = "mark ${if (type == MediaType.MOVIE) "movie" else "show"} $tmdbId unwatched" + (eps?.let { " (${it.size} episode${if (it.size == 1) "" else "s"})" } ?: "")
        // An anime film is kept with the anime: it's taken off by the ids Simkl filed it under (sent as a film,
        // Simkl may not find it there).
        val film = if (type == MediaType.MOVIE) lib()?.shows?.firstOrNull { animeFilmId(it) == tmdbId } else null
        val body = film?.let { f ->
            val ids = (f.optJSONObject("show") ?: f.optJSONObject("anime"))?.optJSONObject("ids")
            ids?.let { JSONObject().put("shows", JSONArray().put(JSONObject().put("ids", it))) }
        } ?: historyBody(type, tmdbId, eps)
        return took(what, post("sync/history/remove", body), removing = true).also {
            // Un-watched: the check mark goes at once (the library is read again in full, 1-2 requests,
            // rather than waiting for Simkl's times to move, which left the mark and the row as they were).
            if (it) forceFull += if (type == MediaType.MOVIE) listOf("movies", "anime") else listOf("shows", "anime")
            changed()
        }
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
            took("watched ${if (event.type == MediaType.MOVIE) "movie" else "show"} ${event.tmdbId}", post("sync/history", historyBody(event.type, event.tmdbId, eps)))
                .also { if (it && event.type == MediaType.TV) setPicks(splits.picks - event.tmdbId) }
        } else if (event.progressPct >= 2) {
            val body = JSONObject().put("progress", Math.round(event.progressPct * 100) / 100.0)
            if (event.type == MediaType.MOVIE) body.put("movie", JSONObject().put("ids", idsFor(event.type, event.tmdbId)))
            else {
                val split = splitFor(event.tmdbId)
                if (split != null) {
                    val (s, e) = split.toSimkl(event.tmdbId, event.season ?: return false, event.episode ?: return false) ?: return false
                    body.put("show", JSONObject().put("ids", JSONObject().put("simkl", split.simkl)))
                    body.put("episode", JSONObject().put("season", s).put("number", e))
                } else {
                    body.put("show", JSONObject().put("ids", idsFor(event.type, event.tmdbId)).put("use_tvdb_anime_seasons", true))
                    body.put("episode", JSONObject().put("season", event.season).put("number", event.episode))
                }
            }
            post("scrobble/pause", body).ok
        } else true
        changed()
        return ok
    }
}
