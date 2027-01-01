package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.HttpResult
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.core.urlEncode
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

data class MdbList(val id: String, val name: String, val count: Int, val dynamic: Boolean = false)

/** One score from MDBList's ratings (IMDb, Rotten Tomatoes, Metacritic, Letterboxd…). */
data class Rating(val source: String, val label: String, val text: String, val value: Double = 0.0)

/** The rating sources ValFlix can show, in the order they're shown, with their names in Settings. */
object RatingSources {
    val ALL = listOf(
        "imdb" to "IMDb",
        "tomatoes" to "Rotten Tomatoes",
        "popcorn" to "RT Audience",
        "metacritic" to "Metacritic",
        "letterboxd" to "Letterboxd",
        "trakt" to "Trakt",
        "tmdb" to "TMDb",
        "mdblist" to "MDBList score",
        "rogerebert" to "Roger Ebert",
        "myanimelist" to "MyAnimeList",
    )

    /** The setting for one source; every source starts switched on, except Roger Ebert and MyAnimeList on new installs. */
    fun key(source: String) = "ratings.src.$source"
}

/**
 * MDBList, signed in with a device code (scan the QR, or enter the code at mdblist.com/oauth/device), or,
 * as a fallback, linked with the user's own API key: lists (theirs and public ones), the watchlist,
 * watch history, resume points, scrobbling and the ratings from other sites.
 * Calls are paced to MDBList's limits (about 3 reads and 1 write a second) and the library is
 * kept for a few minutes, since free accounts also have a daily allowance.
 */
class MdbListAccount(private val prefs: Prefs, private val tmdb: Tmdb) : MetaAccount, DeviceLinkable, KeyLinkable, WatchTracker, ListService, Rater {
    override val id = "mdblist"
    override val name = "MDBList"
    override val keyUrl = "https://mdblist.com/preferences/"
    private val api = "https://api.mdblist.com/"
    private val key get() = prefs.str("mdblist.key")
    private val token get() = prefs.str("mdblist.token")
    private val clientId get() = prefs.mdblistClientId
    private val reads = Pacer(340)
    private val writes = Pacer(1100)

    override val linked: Boolean get() = token.isNotBlank() || key.isNotBlank()
    override fun unlink() {
        prefs.remove("mdblist.key", "mdblist.token", "mdblist.refresh", "mdblist.expires")
        signIn.forget()
        watched.drop(); playback.drop(); watchlist.drop(); collection.drop(); recs.drop(); upNext.drop()
    }

    override val needsRelink: Boolean get() = token.isNotBlank() && signIn.rejected

    /** A code sign-in lasts about 30 days and is renewed a day early; a key link needs no renewing. */
    private val signIn = SignIn(
        prefs, "mdblist", "MDBList", "mdblist.token", "mdblist.refresh", "mdblist.expires",
        earlySec = 86400,
        send = { code -> Http.postFormOnce("${api}oauth/token/", listOf("grant_type" to "refresh_token", "refresh_token" to code, "client_id" to clientId)) },
        values = { o ->
            buildMap {
                put("mdblist.token", o.optString("access_token"))
                o.str("refresh_token")?.let { put("mdblist.refresh", it) }
                put("mdblist.expires", System.currentTimeMillis() / 1000 + o.optLong("expires_in", 2_592_000L))
                // The token takes over from a key linked before.
                put("mdblist.key", null)
            }
        },
        onGone = { unlink() },
    )

    /** Code sign-ins go through [signIn]; a key link is sent as it is. */
    private suspend fun authed(request: suspend () -> HttpResult): HttpResult =
        if (token.isNotBlank()) signIn.call(request) else request()

    /** Signed in with a code: the token goes in a header. Linked with a key: the key goes on the address. */
    private fun url(path: String): String =
        if (token.isNotBlank()) "$api$path" else "$api$path${if ('?' in path) "&" else "?"}apikey=${key.urlEncode()}"

    private fun headers(): Map<String, String> =
        if (token.isNotBlank()) mapOf("Authorization" to "Bearer $token") else emptyMap()

    private suspend fun get(path: String): HttpResult =
        authed { reads.call { Http.get(url(path), headers(), timeoutSec = 45) } }
            .also { if (!it.ok && !it.body.contains("signin_expired")) AppLog.w("mdblist", "GET ${path.substringBefore('?')} -> HTTP ${it.code} ${it.body.take(160)}") }

    private suspend fun post(path: String, body: JSONObject): HttpResult =
        authed { writes.call { Http.postJson(url(path), body.toString(), headers()) } }
            .also { if (!it.ok && !it.body.contains("signin_expired")) AppLog.w("mdblist", "POST $path -> HTTP ${it.code} ${it.body.take(160)}") }

    // ---- Sign-in: device code (with QR), or an API key as the fallback ----

    override val codeLinking: Boolean get() = clientId.isNotBlank()

    override suspend fun startDeviceLink(): DeviceCode? {
        if (clientId.isBlank()) return null
        val res = Http.postForm("${api}oauth/device-authorization/", listOf("client_id" to clientId, "scope" to "write"))
        val o = res.obj()
        val deviceCode = o?.str("device_code")
        if (o == null || deviceCode == null) { AppLog.w("mdblist", "device code -> HTTP ${res.code} ${res.body.take(160)}"); return null }
        val userCode = o.optString("user_code")
        var interval = o.optInt("interval", 5)
        var reason: String? = null
        return DeviceCode(
            userCode = userCode,
            verifyUrl = o.str("verification_uri") ?: "https://mdblist.com/oauth/device/",
            intervalSec = interval,
            expiresInSec = o.optInt("expires_in", 300),
            qrUrl = o.str("verification_uri_complete")
                ?: "${(o.str("verification_uri") ?: "https://mdblist.com/oauth/device/")}?user_code=$userCode",
            failureReason = { reason },
        ) {
            val r = Http.postForm(
                "${api}oauth/token/",
                listOf("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "device_code" to deviceCode, "client_id" to clientId),
            )
            val body = r.obj()
            when (body?.str("error")) {
                null -> if (body?.str("access_token") != null) { signIn.save(body); PollResult.DONE } else PollResult.PENDING
                "slow_down" -> PollResult.SLOW_DOWN
                "authorization_pending" -> PollResult.PENDING
                "expired_token" -> { reason = "The code expired before it was approved. Close this and try again."; PollResult.FAILED }
                "access_denied" -> { reason = "The sign-in was turned down on MDBList."; PollResult.FAILED }
                "invalid_client" -> { reason = "MDBList rejected ValFlix's app."; PollResult.FAILED }
                else -> PollResult.PENDING
            }
        }
    }

    override suspend fun linkWithKey(key: String): String? {
        val res = Http.get("${api}user?apikey=${key.trim().urlEncode()}")
        if (!res.ok || res.obj()?.has("error") == true) return "MDBList didn't accept that key."
        prefs.remove("mdblist.token", "mdblist.refresh", "mdblist.expires")
        signIn.forget()
        prefs.set("mdblist.key", key.trim())
        return null
    }

    override suspend fun status(): String? {
        val o = get("user").obj() ?: return null
        return o.str("username") ?: o.str("name") ?: "Linked"
    }

    // ---- Lists ----

    override val canLike = false
    override val canCreate = true

    suspend fun lists(): List<MdbList> {
        if (!linked) return emptyList()
        val arr = get("lists/user").arr() ?: return emptyList()
        return arr.objects().mapNotNull {
            MdbList(it.str("id") ?: return@mapNotNull null, it.optString("name"), it.optInt("items", 0), it.optBoolean("dynamic", false))
        }
    }

    private fun asList(l: MdbList, owner: String = "") =
        TraktList(l.name, owner, owner, l.id, l.count, 0, if (l.dynamic) "Smart list" else "", service = id)

    override suspend fun myLists(): List<TraktList> = lists().map { asList(it) }

    /** Every title on a list, page by page (MDBList says when there's more). */
    suspend fun listItems(listId: String): List<Ref> {
        val out = mutableListOf<Ref>()
        var offset = 0
        repeat(40) {
            val res = get("lists/$listId/items?limit=500&offset=$offset")
            val page = res.arr()?.objects() ?: res.obj()?.let { o ->
                o.optJSONArray("movies")?.objects().orEmpty() + o.optJSONArray("shows")?.objects().orEmpty()
            } ?: return out.distinct()
            out += page.mapNotNull { o ->
                val type = if (o.optString("mediatype") == "show") MediaType.TV else MediaType.MOVIE
                val tid = o.optJSONObject("ids")?.let { tmdbIdOf(it) } ?: o.optString("id").toIntOrNull() ?: o.optString("tmdb_id").toIntOrNull()
                tid?.let { type to it }
            }
            val more = res.header("x-has-more")?.equals("true", true) == true ||
                res.obj()?.optJSONObject("pagination")?.optBoolean("has_more") == true
            if (!more || page.isEmpty()) return out.distinct()
            offset += page.size
        }
        return out.distinct()
    }

    override suspend fun listItems(user: String, listId: String): List<Ref> = listItems(listId)

    private fun itemsBody(type: MediaType, tmdbId: Int) =
        JSONObject().put(if (type == MediaType.MOVIE) "movies" else "shows", JSONArray().put(JSONObject().put("tmdb", tmdbId)))

    private fun refusal(r: HttpResult) = when (r.code) {
        403 -> "MDBList says this account has reached its list limit"
        401 -> "MDBList didn't accept the key. Try linking it again"
        404 -> "MDBList couldn't find that list"
        else -> r.obj()?.str("error") ?: "MDBList didn't accept that (error ${r.code})"
    }

    override suspend fun addToList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        if (list.description == "Smart list") return ListResult(false, "Smart lists fill themselves; they can't be changed by hand")
        val r = post("lists/${list.id}/items/add", itemsBody(type, tmdbId))
        return if (r.ok) ListResult(true) else ListResult(false, refusal(r))
    }

    override suspend fun removeFromList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        if (list.description == "Smart list") return ListResult(false, "Smart lists fill themselves; they can't be changed by hand")
        val r = post("lists/${list.id}/items/remove", itemsBody(type, tmdbId))
        return if (r.ok) ListResult(true) else ListResult(false, refusal(r))
    }

    override suspend fun createList(name: String): Pair<ListResult, TraktList?> {
        val r = post("lists/user/add", JSONObject().put("name", name).put("private", true))
        if (!r.ok) return ListResult(false, refusal(r)) to null
        val o = r.obj()
        val made = (o?.str("id") ?: o?.optJSONObject("list")?.str("id"))?.let { TraktList(name, "", "", it, 0, 0, "", service = id) }
            ?: lists().firstOrNull { it.name == name }?.let { asList(it) }
        return ListResult(made != null, if (made == null) "MDBList made the list but didn't say which" else null) to made
    }

    /** Public MDBList lists matching [query]. */
    override suspend fun searchLists(query: String): List<TraktList> {
        if (!linked || query.isBlank()) return emptyList()
        return get("lists/search?query=${query.urlEncode()}").arr()?.objects().orEmpty().mapNotNull { o ->
            val lid = o.str("id") ?: return@mapNotNull null
            val owner = o.str("user_name") ?: o.str("username") ?: ""
            TraktList(o.optString("name"), owner, owner, lid, o.optInt("items", 0), o.optInt("likes", 0), "", service = id)
        }.filter { it.count > 0 }
    }

    /** Your lists as rows (up to four, each its own row). */
    override suspend fun shelves(): List<Pair<String, List<Ref>>> {
        if (!linked) return emptyList()
        return lists().take(4).map { it.name to listItems(it.id).take(200) }.filter { it.second.isNotEmpty() }
    }

    // ---- Ratings from other sites ----

    /**
     * Ratings already fetched (they barely move), kept a day so reopening a page costs nothing, and saved
     * so a restart doesn't spend the daily allowance on them again.
     */
    private val ratingCache = object : LinkedHashMap<String, Pair<Long, List<Rating>>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<Rating>>>?) = size > 300
    }
    @Volatile private var ratingsLoaded = false
    private val ratingsFile get() = java.io.File(prefs.filesDir, "mdblist_ratings.json")

    private fun loadRatings() {
        if (ratingsLoaded) return
        ratingsLoaded = true
        runCatching {
            val f = ratingsFile
            if (!f.exists()) return
            val o = JSONObject(f.readText())
            val now = System.currentTimeMillis()
            synchronized(ratingCache) {
                for (k in o.keys()) {
                    val e = o.optJSONObject(k) ?: continue
                    val at = e.optLong("at")
                    if (now - at > 24 * 3_600_000L) continue
                    val list = e.optJSONArray("r")?.objects().orEmpty().map {
                        Rating(it.optString("s"), it.optString("l"), it.optString("t"), it.optDouble("v", 0.0))
                    }
                    ratingCache[k] = at to list
                }
            }
        }
    }

    private fun saveRatings() = runCatching {
        val o = JSONObject()
        synchronized(ratingCache) {
            for ((k, v) in ratingCache) o.put(k, JSONObject().put("at", v.first).put("r", org.json.JSONArray(v.second.map {
                JSONObject().put("s", it.source).put("l", it.label).put("t", it.text).put("v", it.value)
            })))
        }
        ratingsFile.writeText(o.toString())
    }

    /**
     * How much of today's allowance is used (free accounts get 1,000 requests a day), checked at most
     * every 30 minutes. Near the end, ratings (the least important requests) are skipped until tomorrow.
     */
    @Volatile private var quotaCheckedAt = 0L
    @Volatile private var quotaLow = false

    private suspend fun checkQuota() {
        if (System.currentTimeMillis() - quotaCheckedAt < 30 * 60_000L) return
        quotaCheckedAt = System.currentTimeMillis()
        val o = get("user").obj() ?: return
        val limit = o.optLong("api_requests", 0L)
        val used = o.optLong("api_requests_count", 0L)
        if (limit <= 0) return
        val low = used >= limit * 0.9
        if (low != quotaLow) AppLog.w("mdblist", if (low) "$used of $limit daily requests used: ratings paused until tomorrow" else "daily allowance back ($used of $limit used)")
        else if (used >= limit / 2) AppLog.i("mdblist", "$used of $limit daily requests used")
        quotaLow = low
    }

    /**
     * IMDb, Rotten Tomatoes (critics and audience), Metacritic, Letterboxd and more, as MDBList has them,
     * plus MDBList's own score. TMDb's isn't here: the page has it already (see DetailsScreen).
     */
    suspend fun ratings(type: MediaType, tmdbId: Int): List<Rating> {
        if (!linked) return emptyList()
        val cacheKey = "${type.path}:$tmdbId"
        if (!ratingsLoaded) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { loadRatings() }
        synchronized(ratingCache) { ratingCache[cacheKey] }?.takeIf { System.currentTimeMillis() - it.first < 24 * 3_600_000L }?.let { return it.second }
        checkQuota()
        if (quotaLow) return emptyList()
        val o = get("tmdb/${if (type == MediaType.MOVIE) "movie" else "show"}/$tmdbId").obj() ?: return emptyList()
        val list = o.optJSONArray("ratings")?.objects().orEmpty().mapNotNull { r ->
            val source = r.optString("source")
            val value = r.opt("value")?.takeIf { it != JSONObject.NULL }?.toString()?.toDoubleOrNull() ?: return@mapNotNull null
            if (value <= 0) return@mapNotNull null
            ratingLabel(source, value)?.let { (label, text) -> Rating(source, label, text, value) }
        }.toMutableList()
        o.opt("score")?.takeIf { it != JSONObject.NULL }?.toString()?.toDoubleOrNull()?.takeIf { it > 0 }?.let { s ->
            list += Rating("mdblist", "MDBList", s.toInt().toString(), s)
        }
        val out = list.distinctBy { it.label }.sortedBy { RATING_ORDER.indexOf(it.source).let { i -> if (i < 0) 99 else i } }
        synchronized(ratingCache) { ratingCache[cacheKey] = System.currentTimeMillis() to out }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { saveRatings() }
        return out
    }

    // ---- The library, kept briefly ----

    private class Watched(val movies: Map<Int, Long>, val episodes: Map<Int, Map<String, Long>>)

    /**
     * MDBList's last activities: the library is read again only after something changed (free accounts
     * have a daily allowance). Asked at most once a minute; if MDBList doesn't answer it, the lists
     * simply expire by time as before.
     */
    @Volatile private var activitiesMissing = false
    // Every 5 minutes at most: each look counts against the daily allowance (1,000 on free accounts).
    // ValFlix's own changes drop it (see changed), so they still show at once.
    private val activity = ChangeStamp(5 * 60_000L) stamp@{
        if (activitiesMissing || !linked) return@stamp null
        val r = authed { reads.call { Http.get(url("sync/last_activities"), headers(), timeoutSec = 20) } }
        if (r.code == 404) { activitiesMissing = true; AppLog.i("mdblist", "no last activities here: lists refresh by time") }
        // server_time is MDBList's clock, new on every answer: left out, or every check looks like a change.
        r.takeIf { it.ok }?.body?.let { body ->
            logActivityChange(body)
            runCatching { JSONObject(body).apply { remove("server_time") }.toString() }.getOrDefault(body)
        }
    }

    /**
     * Which parts of MDBList's last activities changed (the first 5 real changes a run), for the log.
     * server_time, its clock, moves on every answer and isn't counted.
     */
    @Volatile private var lastActivities: JSONObject? = null
    @Volatile private var loggedChanges = 0
    private fun logActivityChange(body: String) {
        val now = runCatching { JSONObject(body) }.getOrNull() ?: return
        val before = lastActivities
        lastActivities = now
        if (before == null || loggedChanges >= 5) return
        fun flat(o: JSONObject, prefix: String = ""): Map<String, String> = buildMap {
            o.keys().forEach { k -> o.optJSONObject(k)?.let { putAll(flat(it, "$prefix$k.")) } ?: put("$prefix$k", o.opt(k).toString()) }
        }
        val a = flat(before)
        val b = flat(now)
        val moved = (a.keys + b.keys).filter { it != "server_time" && a[it] != b[it] }
        if (moved.isEmpty()) return
        loggedChanges++
        AppLog.i("mdblist", "last activities changed: " + moved.take(6).joinToString { "$it ${a[it]} -> ${b[it]}" })
    }

    override fun freshen() = activity.drop()

    override suspend fun activityStamp(): String? = if (linked) activity.current() else null

    private val watched = Cached<Watched>(5 * 60_000L, activity)
    private val playback = Cached<List<JSONObject>>(3 * 60_000L, activity)
    private val watchlist = Cached<List<RowEntry>>(5 * 60_000L, activity)

    private suspend fun watchedLib(): Watched? = if (!linked) null else watched.get {
        val movies = HashMap<Int, Long>()
        val episodes = HashMap<Int, HashMap<String, Long>>()
        var cursor: String? = null
        var ok = false
        var pages = 0
        do {
            val res = get("sync/watched?limit=1000" + (cursor?.let { "&cursor=${it.urlEncode()}" } ?: ""))
            // Every page or none: a list cut short would take check marks away.
            val o = res.obj() ?: return@get null
            ok = true
            o.optJSONArray("movies")?.objects()?.forEach { e ->
                tmdbIdOf(e.optJSONObject("movie")?.optJSONObject("ids"))?.let { movies[it] = timeOf(e, "last_watched_at", "watched_at") }
            }
            o.optJSONArray("episodes")?.objects()?.forEach { e ->
                val ep = e.optJSONObject("episode") ?: return@forEach
                val show = tmdbIdOf(ep.optJSONObject("show")?.optJSONObject("ids")) ?: return@forEach
                episodes.getOrPut(show) { HashMap() }["${ep.optInt("season")}:${ep.optInt("number")}"] = timeOf(e, "last_watched_at", "watched_at")
            }
            cursor = o.optJSONObject("pagination")?.str("next_cursor")
        } while (cursor != null && ++pages < 30)
        if (ok) Watched(movies, episodes) else null
    }

    private suspend fun paused(): List<JSONObject> = if (!linked) emptyList() else playback.get {
        val res = get("sync/playback")
        res.arr()?.objects() ?: res.obj()?.let { o -> o.optJSONArray("movies")?.objects().orEmpty() + o.optJSONArray("episodes")?.objects().orEmpty() }
    }.orEmpty()

    private suspend fun watchlistEntries(): List<RowEntry> = if (!linked) emptyList() else watchlist.get {
        val out = mutableListOf<RowEntry>()
        var cursor: String? = null
        var ok = false
        var pages = 0
        do {
            val res = get("watchlist/items?limit=200" + (cursor?.let { "&cursor=${it.urlEncode()}" } ?: ""))
            val items = res.arr()?.objects() ?: res.obj()?.let { o ->
                o.optJSONArray("movies")?.objects().orEmpty() + o.optJSONArray("shows")?.objects().orEmpty()
            } ?: return@get null
            ok = true
            items.forEach { o ->
                val type = if (o.optString("mediatype") == "show") MediaType.TV else MediaType.MOVIE
                val tid = o.optJSONObject("ids")?.let { tmdbIdOf(it) } ?: o.optString("id").toIntOrNull() ?: return@forEach
                out += RowEntry(type, tid, at = timeOf(o, "watchlisted_at", "listed_at", "added_at"))
            }
            cursor = res.obj()?.optJSONObject("pagination")?.str("next_cursor")
        } while (cursor != null && ++pages < 20)
        if (ok) out else null
    }.orEmpty()

    private val collection = Cached<List<RowEntry>>(30 * 60_000L, activity)

    /** The movies and shows you collected on MDBList (sync/collection, read like Trakt's): a show once, dated by its newest item. */
    private suspend fun collectionEntries(): List<RowEntry> = if (!linked) emptyList() else collection.get {
        val movies = LinkedHashMap<Int, Long>()
        val shows = LinkedHashMap<Int, Long>()
        var cursor: String? = null
        var pages = 0
        do {
            val res = get("sync/collection?limit=1000" + (cursor?.let { "&cursor=${it.urlEncode()}" } ?: ""))
            // Every page or none, like the watched list.
            val o = res.obj() ?: run { AppLog.w("mdblist", "collection: couldn't read it (${res.code})"); return@get null }
            o.optJSONArray("movies")?.objects()?.forEach { e ->
                tmdbIdOf(e.optJSONObject("movie")?.optJSONObject("ids"))?.let { movies[it] = maxOf(movies[it] ?: 0L, timeOf(e, "collected_at", "last_collected_at", "added_at")) }
            }
            o.optJSONArray("shows")?.objects()?.forEach { e ->
                tmdbIdOf(e.optJSONObject("show")?.optJSONObject("ids"))?.let { shows[it] = maxOf(shows[it] ?: 0L, timeOf(e, "last_collected_at", "collected_at", "added_at")) }
            }
            o.optJSONArray("episodes")?.objects()?.forEach { e ->
                val ids = e.optJSONObject("episode")?.optJSONObject("show")?.optJSONObject("ids") ?: e.optJSONObject("show")?.optJSONObject("ids")
                tmdbIdOf(ids)?.let { shows[it] = maxOf(shows[it] ?: 0L, timeOf(e, "collected_at", "last_collected_at", "added_at")) }
            }
            cursor = o.optJSONObject("pagination")?.str("next_cursor")
        } while (cursor != null && ++pages < 20)
        AppLog.i("mdblist", "collection: ${movies.size} movies, ${shows.size} shows")
        movies.map { (id, at) -> RowEntry(MediaType.MOVIE, id, at = at) } + shows.map { (id, at) -> RowEntry(MediaType.TV, id, at = at) }
    }.orEmpty()

    /**
     * MDBList's recommendations, for the Recommended rows when MDBList is the watch provider. Its sections
     * come from lists/recommended ({"sections": [{slug, label}]}): supporters get their own ("Recommended", "Because You Watched"), every
     * account gets "Rising Fast" (what's climbing on MDBList, the same for everyone). The first section
     * that answers is used, and kept 6 hours to spare the daily request allowance.
     */
    private val recs = Cached<List<RowEntry>>(6 * 3600_000L)

    private fun entryOf(o: JSONObject): RowEntry? {
        val type = when ((o.str("mediatype") ?: o.str("media_type") ?: o.str("type")).orEmpty().lowercase()) {
            "show", "tv", "series" -> MediaType.TV
            else -> MediaType.MOVIE
        }
        val inner = o.optJSONObject("movie") ?: o.optJSONObject("show")
        val tid = (o.optJSONObject("ids") ?: inner?.optJSONObject("ids"))?.let { tmdbIdOf(it) }
            ?: o.optString("tmdb_id").toIntOrNull() ?: o.optString("id").toIntOrNull() ?: return null
        return RowEntry(if (o.has("show")) MediaType.TV else type, tid)
    }

    private suspend fun recommendations(): List<RowEntry> = if (!linked) emptyList() else recs.get {
        val listed = get("lists/recommended")
        val sections = listed.arr()?.objects() ?: listed.obj()?.let { o ->
            (o.optJSONArray("sections") ?: o.optJSONArray("lists") ?: o.optJSONArray("items"))?.objects()
        }.orEmpty()
        val slugs = sections.mapNotNull { it.str("slug") ?: it.str("section") ?: it.str("id") }
        AppLog.i("mdblist", "recommendation sections: " + slugs.joinToString().ifBlank { "none listed (${listed.code})" })
        val order = listOf("recommended", "because-watched", "rising").filter { it in slugs }.ifEmpty { listOf("rising") }
        for (slug in order) {
            // A section's titles are read like a list's: lists/recommended/{section}/items.
            val r = get("lists/recommended/$slug/items?limit=100")
            val o = r.obj()
            val items = r.arr()?.objects() ?: o?.let {
                it.optJSONArray("items")?.objects() ?: (it.optJSONArray("movies")?.objects().orEmpty() + it.optJSONArray("shows")?.objects().orEmpty())
            }.orEmpty()
            val out = items.mapNotNull { entryOf(it) }.distinctBy { it.type to it.tmdbId }
            if (out.isNotEmpty()) {
                AppLog.i("mdblist", "recommendations: ${out.size} from \"$slug\"")
                return@get out
            }
            AppLog.i("mdblist", "recommendations \"$slug\": nothing (${r.code}${o?.str("error")?.let { ", $it" } ?: ""})")
        }
        emptyList()
    }.orEmpty()

    private fun changed() { watched.drop(); playback.drop(); upNext.drop(); dropped.drop(); activity.drop() }

    // ---- Drop: MDBList's Dropped flag, shows only (sync/dropped); a movie is kept on the device ----

    private val dropped = Cached<Set<String>>(10 * 60_000L, activity)

    override suspend fun droppedKeys(): Set<String>? = if (!linked) null else dropped.get {
        val keys = HashSet<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val r = get("sync/dropped?limit=1000" + (cursor?.let { "&cursor=${it.urlEncode()}" } ?: ""))
            if (!r.ok) return@get null
            val o = r.obj() ?: return@get null
            o.optJSONArray("shows")?.objects()?.forEach { row ->
                val ids = (row.optJSONObject("show") ?: row).optJSONObject("ids")
                ids?.optInt("tmdb", 0)?.takeIf { it > 0 }?.let { keys += "t:$it" }
            }
            val pg = o.optJSONObject("pagination")
            cursor = pg?.optString("next_cursor")?.takeIf { it.isNotBlank() && it != "null" && pg.optBoolean("has_more", true) }
        } while (cursor != null && ++pages < 20)
        keys
    }

    override suspend fun setDropped(type: MediaType, tmdbId: Int, dropped: Boolean): Boolean? {
        if (type != MediaType.TV) return null
        if (!linked) return false
        val path = "sync/dropped" + if (dropped) "" else "/remove"
        val r = post(path, JSONObject().put("shows", JSONArray().put(JSONObject().put("ids", JSONObject().put("tmdb", tmdbId)))))
        if (!r.ok) AppLog.w("mdblist", "POST $path -> HTTP ${r.code} ${r.body.take(160)}")
        changed()
        return r.ok
    }

    override suspend fun watchedMovieIds(): Set<Int>? = watchedLib()?.movies?.keys

    /** Every show's watched episodes in one go, so Home's show cards get check marks without opening each show. */
    override val listsWatchedShows: Boolean get() = linked

    override suspend fun watchedShows(): Map<Int, Set<String>>? =
        watchedLib()?.episodes?.mapValues { (_, eps) -> eps.keys.filter { !it.startsWith("0:") }.toSet() }?.filterValues { it.isNotEmpty() }

    override suspend fun lastWatched(): Map<Int, Long> =
        watchedLib()?.episodes?.mapValues { (_, eps) -> eps.values.maxOrNull() ?: 0L }?.filterValues { it > 0 }.orEmpty()

    override suspend fun showWatchedEpisodes(tmdbId: Int, imdbId: String?): Set<String>? =
        watchedLib()?.episodes?.get(tmdbId)?.keys ?: if (linked) emptySet() else null

    // ---- Sync watch providers ----

    override val canSync: Boolean get() = linked

    /** From the watched library already kept here, with its times, and the resume points with theirs. */
    override suspend fun syncRead(): SyncData? {
        val lib = watchedLib() ?: return null
        val resume = HashMap<String, Pair<Float, Long>>()
        paused().forEach { o ->
            val pct = o.optDouble("progress", 0.0).toFloat()
            val at = isoToMs(o.optString("paused_at"))
            if (o.optString("type") == "movie") tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))?.let { resume["m:$it"] = pct to at }
            else {
                val show = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids"))
                val ep = o.optJSONObject("episode")
                if (show != null && ep != null) resume["e:$show:${ep.optInt("season")}:${ep.optInt("number")}"] = pct to at
            }
        }
        return SyncData(
            lib.movies,
            lib.episodes.mapValues { (_, eps) -> eps.filterKeys { !it.startsWith("0:") } }.filterValues { it.isNotEmpty() },
            resume,
        )
    }

    override suspend fun syncAdd(movies: Map<Int, Long>, episodes: Map<Int, Map<String, Long>>, done: (Int) -> Unit): Boolean {
        if (!linked) return false
        var sent = 0
        try {
            for ((body, n) in historyBatches(movies, episodes, 500, { o, at -> if (at > 0) o.put("watched_at", msToIso(at)) })) {
                val r = post("sync/watched", body)
                if (!r.ok) { AppLog.w("mdblist", "sync: POST sync/watched -> HTTP ${r.code} ${r.body.take(160)}"); return false }
                sent += n; done(sent)
            }
        } finally { changed() }
        return true
    }

    override fun syncRequests(movies: Int, episodes: Map<Int, Map<String, Long>>): Int = (movies + episodes.values.sumOf { it.size } + 499) / 500

    override suspend fun playbackProgress(): Map<String, Float>? {
        if (!linked) return null
        val out = HashMap<String, Float>()
        paused().forEach { o ->
            val pct = o.optDouble("progress", 0.0).toFloat()
            if (o.optString("type") == "movie") tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))?.let { out["m:$it"] = pct }
            else {
                val show = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids"))
                val ep = o.optJSONObject("episode")
                if (show != null && ep != null) out["e:$show:${ep.optInt("season")}:${ep.optInt("number")}"] = pct
            }
        }
        return out
    }

    // ---- Rows ----

    override val rowKinds = setOf(
        RowKind.CONTINUE, RowKind.SHOWS_NEXT, RowKind.MOVIES_IN_PROGRESS, RowKind.MOVIES_RECENT,
        RowKind.SHOWS_RECENT, RowKind.WATCHLIST_MOVIES, RowKind.WATCHLIST_SHOWS,
        RowKind.RECOMMENDED_MOVIES, RowKind.RECOMMENDED_SHOWS, RowKind.COLLECTION_MOVIES, RowKind.COLLECTION_SHOWS,
    )

    private suspend fun pausedEntries(): List<RowEntry> = paused().mapNotNull { o ->
        val pct = o.optDouble("progress", 0.0).toFloat()
        if (pct < 2f || pct > 92f) return@mapNotNull null
        val at = timeOf(o, "paused_at", "updated_at")
        if (o.optString("type") == "movie") tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))?.let { RowEntry(MediaType.MOVIE, it, progress = pct, at = at) }
        else {
            val show = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) ?: return@mapNotNull null
            val ep = o.optJSONObject("episode") ?: return@mapNotNull null
            RowEntry(MediaType.TV, show, ep.optInt("season"), ep.optInt("number"), pct, at)
        }
    }

    /**
     * MDBList's own Up Next (GET upnext): the shows you're in the middle of, its version of Next Episode.
     * Where an entry names its next episode, that's used as is; where it doesn't, ValFlix works that one
     * show's next episode out from your history (after the furthest one you've seen). Kept like the watched
     * list: until MDBList reports a change. One entry is logged once a run, to see what MDBList sends.
     */
    private val upNext = Cached<List<JSONObject>>(30 * 60_000L, activity)
    @Volatile private var sampledUpNext = false
    @Volatile private var loggedUpNext = ""

    private fun JSONObject.int(vararg keys: String): Int? =
        keys.firstNotNullOfOrNull { k -> if (has(k) && !isNull(k)) optString(k).toIntOrNull() else null }

    /** When Up Next was last read from MDBList: read again after 6 hours even if nothing of yours changed (a new episode may have aired). */
    @Volatile private var upNextReadAt = 0L

    private suspend fun upNextItems(): List<JSONObject>? = if (!linked) null else {
        if (upNextReadAt > 0 && System.currentTimeMillis() - upNextReadAt > 6 * 3_600_000L) upNext.drop()
        upNext.get {
        upNextReadAt = System.currentTimeMillis()
        val out = mutableListOf<JSONObject>()
        var offset = 0
        var pages = 0
        while (pages++ < 10) {
            val res = get("upnext?limit=100&offset=$offset")
            val o = res.obj()
            val items = res.arr()?.objects() ?: o?.optJSONArray("items")?.objects()
            if (items == null) { AppLog.w("mdblist", "up next: couldn't read it (${res.code})"); return@get null }
            out += items
            if (o?.optBoolean("has_more") != true || items.isEmpty()) break
            offset += items.size
        }
        if (!sampledUpNext && out.isNotEmpty()) {
            sampledUpNext = true
            AppLog.i("mdblist", "up next sample: " + out.first().toString().take(400))
        }
        out
        }
    }

    /** The episode an Up Next entry names as next, if it names one (MDBList's docs don't say how; several shapes are read). */
    private fun namedNext(o: JSONObject): Pair<Int, Int>? {
        val ep = o.optJSONObject("next_episode") ?: o.optJSONObject("episode") ?: o.optJSONObject("next")
        val s = ep?.int("season", "season_number") ?: o.int("next_season_number", "next_season")
        val e = ep?.int("number", "episode", "episode_number") ?: o.int("next_episode_number")
        return if (s != null && e != null && s > 0 && e > 0) s to e else null
    }

    /** Next Episode from MDBList's Up Next, newest watched first; null when Up Next can't be read. */
    private suspend fun upNextEpisodes(lib: Watched?): List<RowEntry>? = coroutineScope {
        val items = upNextItems() ?: return@coroutineScope null
        val named = java.util.concurrent.atomic.AtomicInteger()
        val worked = java.util.concurrent.atomic.AtomicInteger()
        val out = items.mapNotNull { o ->
            val show = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids") ?: o.optJSONObject("ids")) ?: return@mapNotNull null
            val at = timeOf(o, "last_watched_at", "watched_at", "updated_at")
            async {
                val seen = lib?.episodes?.get(show).orEmpty()
                namedNext(o)?.let { (s, e) ->
                    if ("$s:$e" in seen) return@async null
                    named.incrementAndGet()
                    return@async RowEntry(MediaType.TV, show, s, e, null, at)
                }
                val furthest = seen.keys.mapNotNull { k -> k.split(":").let { p -> p.getOrNull(0)?.toIntOrNull()?.let { s -> p.getOrNull(1)?.toIntOrNull()?.let { e -> s to e } } } }
                    .filter { it.first > 0 }.maxWithOrNull(compareBy<Pair<Int, Int>>({ it.first }, { it.second })) ?: return@async null
                val d = runCatching { tmdb.details(MediaType.TV, show) }.getOrNull() ?: return@async null
                val next = runCatching { NextUp.nextAired(d, { n -> tmdb.season(show, n) }, furthest.first, furthest.second) }.getOrNull() ?: return@async null
                if ("${next.season}:${next.number}" in seen) return@async null
                worked.incrementAndGet()
                RowEntry(MediaType.TV, show, next.season, next.number, null, at)
            }
        }.mapNotNull { it.await() }.sortedByDescending { it.at }
        val line = "up next: ${items.size} shows, ${named.get()} with their next episode from MDBList, ${worked.get()} worked out here, ${items.size - out.size} caught up or not found"
        if (line != loggedUpNext) { loggedUpNext = line; AppLog.i("mdblist", line) }
        out
    }

    /**
     * Used only when Up Next can't be read: the next aired episode of the 40 shows watched most recently,
     * after the furthest episode you've seen.
     * (Going by the most recently watched episode went wrong for history brought in from elsewhere: those
     * episodes share one watched time, so it often picked episode 1, whose next one was already watched,
     * and the row came up empty.)
     */
    private suspend fun nextEpisodes(lib: Watched): List<RowEntry> = coroutineScope {
        lib.episodes.mapNotNull { (show, eps) ->
            val furthest = eps.keys.mapNotNull { k -> k.split(":").let { p -> p.getOrNull(0)?.toIntOrNull()?.let { s -> p.getOrNull(1)?.toIntOrNull()?.let { e -> s to e } } } }
                .filter { it.first > 0 }.maxWithOrNull(compareBy<Pair<Int, Int>>({ it.first }, { it.second })) ?: return@mapNotNull null
            Triple(show, furthest, eps.values.maxOrNull() ?: 0L)
        }.sortedByDescending { it.third }.take(40).map { (show, furthest, at) ->
            async {
                val (s, e) = furthest
                val d = runCatching { tmdb.details(MediaType.TV, show) }.getOrNull() ?: return@async null
                val next = runCatching { NextUp.nextAired(d, { n -> tmdb.season(show, n) }, s, e) }.getOrNull() ?: return@async null
                if ("${next.season}:${next.number}" in lib.episodes[show].orEmpty()) return@async null
                RowEntry(MediaType.TV, show, next.season, next.number, null, at)
            }
        }.mapNotNull { it.await() }
    }

    /** Next episodes: MDBList's Up Next, or (when that can't be read) ValFlix's own from your history. */
    private suspend fun nextUp(): List<RowEntry> {
        val lib = watchedLib()
        return upNextEpisodes(lib) ?: lib?.let { nextEpisodes(it) }.orEmpty()
    }

    override suspend fun row(kind: RowKind): List<RowEntry>? {
        if (!linked) return null
        return when (kind) {
            RowKind.CONTINUE -> pausedEntries() + nextUp()
            RowKind.SHOWS_NEXT -> pausedEntries().filter { it.type == MediaType.TV } + nextUp()
            RowKind.MOVIES_IN_PROGRESS -> pausedEntries().filter { it.type == MediaType.MOVIE }
            RowKind.MOVIES_RECENT -> watchedLib()?.movies?.map { (id, at) -> RowEntry(MediaType.MOVIE, id, at = at) }?.sortedByDescending { it.at }
            RowKind.SHOWS_RECENT -> watchedLib()?.episodes?.mapNotNull { (show, eps) ->
                // Latest watched; among episodes watched at the same moment (history brought in at once), the furthest.
                val (last, at) = eps.entries.maxWithOrNull(compareBy<Map.Entry<String, Long>>({ it.value },
                    { it.key.substringBefore(':').toIntOrNull() ?: 0 }, { it.key.substringAfter(':').toIntOrNull() ?: 0 })) ?: return@mapNotNull null
                val (s, e) = last.split(":").map { it.toInt() }
                RowEntry(MediaType.TV, show, s, e, null, at)
            }?.sortedByDescending { it.at }
            RowKind.WATCHLIST_MOVIES -> watchlistEntries().filter { it.type == MediaType.MOVIE }
            RowKind.WATCHLIST_SHOWS -> watchlistEntries().filter { it.type == MediaType.TV }
            RowKind.RECOMMENDED_MOVIES -> recommendations().filter { it.type == MediaType.MOVIE }
            RowKind.RECOMMENDED_SHOWS -> recommendations().filter { it.type == MediaType.TV }
            RowKind.COLLECTION_MOVIES -> collectionEntries().filter { it.type == MediaType.MOVIE }.sortedByDescending { it.at }
            RowKind.COLLECTION_SHOWS -> collectionEntries().filter { it.type == MediaType.TV }.sortedByDescending { it.at }
            else -> null
        }
    }

    // ---- Watchlist ----

    override val hasWatchlist = true

    override suspend fun inWatchlist(type: MediaType, tmdbId: Int): Boolean? =
        if (!linked) null else watchlistEntries().any { it.type == type && it.tmdbId == tmdbId }

    override suspend fun addToWatchlist(type: MediaType, tmdbId: Int): Boolean =
        post("watchlist/items/add", itemsBody(type, tmdbId)).ok.also { watchlist.drop() }

    override suspend fun removeFromWatchlist(type: MediaType, tmdbId: Int): Boolean =
        post("watchlist/items/remove", itemsBody(type, tmdbId)).ok.also { watchlist.drop() }

    override suspend fun rate(type: MediaType, tmdbId: Int, rating: Int?): Boolean =
        post("sync/ratings" + if (rating == null) "/remove" else "", ratingBody(type, tmdbId, rating)).ok

    // ---- Watched / unwatched / progress ----

    private fun historyBody(type: MediaType, tmdbId: Int, episodes: List<Pair<Int, Int>>, stamp: Boolean): JSONObject {
        val now = java.time.Instant.now().toString()
        val ids = JSONObject().put("tmdb", tmdbId)
        if (type == MediaType.MOVIE) {
            val m = JSONObject().put("ids", ids).apply { if (stamp) put("watched_at", now) }
            return JSONObject().put("movies", JSONArray().put(m))
        }
        val seasons = JSONArray()
        episodes.groupBy { it.first }.toSortedMap().forEach { (s, eps) ->
            seasons.put(JSONObject().put("number", s).put("episodes", JSONArray().apply {
                eps.forEach { put(JSONObject().put("number", it.second).apply { if (stamp) put("watched_at", now) }) }
            }))
        }
        return JSONObject().put("shows", JSONArray().put(JSONObject().put("ids", ids).put("seasons", seasons)))
    }

    private suspend fun episodesFor(tmdbId: Int, season: Int?, episode: Int?): List<Pair<Int, Int>> =
        if (season != null && episode != null) listOf(season to episode)
        else AiredEpisodes.forMark(tmdb, tmdbId, season).map { it.season to it.number }

    override suspend fun markWatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        val eps = if (type == MediaType.MOVIE) emptyList() else episodesFor(tmdbId, season, episode).ifEmpty { return false }
        return post("sync/watched", historyBody(type, tmdbId, eps, stamp = true)).ok.also { changed() }
    }

    override suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        val eps = if (type == MediaType.MOVIE) emptyList()
        else if (season == null) watchedLib()?.episodes?.get(tmdbId)?.keys?.map { k -> k.split(":").let { it[0].toInt() to it[1].toInt() } }.orEmpty()
        else episodesFor(tmdbId, season, episode)
        if (type == MediaType.TV && eps.isEmpty()) return true
        return post("sync/watched/remove", historyBody(type, tmdbId, eps, stamp = false)).ok.also { changed() }
    }

    private fun scrobbleBody(type: MediaType, tmdbId: Int, season: Int?, episode: Int?, pct: Double): JSONObject {
        val ids = JSONObject().put("tmdb", tmdbId)
        val body = JSONObject().put("progress", pct)
        if (type == MediaType.MOVIE) body.put("movie", JSONObject().put("ids", ids))
        else body.put("show", JSONObject().put("ids", ids).put("season", JSONObject().put("number", season).put("episode", JSONObject().put("number", episode))))
        return body
    }

    override suspend fun clearPlayback(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) {
        if (!linked) return
        val targets = paused().filter { o ->
            if (type == MediaType.MOVIE) tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids")) == tmdbId
            else {
                val ep = o.optJSONObject("episode")
                tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) == tmdbId &&
                    (season == null || (ep?.optInt("season") == season && ep.optInt("number") == episode))
            }
        }
        targets.forEach { o ->
            val ep = o.optJSONObject("episode")
            post("scrobble/clear", scrobbleBody(type, tmdbId, ep?.optInt("season"), ep?.optInt("number"), 0.0).apply { remove("progress") })
        }
        changed()
    }

    /** When playback stops: MDBList counts it as watched past the credits, and keeps a resume point otherwise. */
    override suspend fun scrobble(event: WatchEvent): Boolean {
        if (!linked) return false
        if (event.progressPct < 2) return true
        // MDBList takes at most 5 digits (e.g. 15.17 or 100.00).
        val pct = Math.round(event.progressPct.coerceIn(0.0, 100.0) * 100) / 100.0
        val ok = post("scrobble/stop", scrobbleBody(event.type, event.tmdbId, event.season, event.episode, pct)).ok
        changed()
        return ok
    }

    companion object {
        /** The order ratings are shown in (each can be switched off in Settings › Appearance › Ratings). */
        val RATING_ORDER = listOf("imdb", "tomatoes", "popcorn", "tomatoesaudience", "metacritic", "letterboxd", "trakt", "tmdb", "mdblist", "rogerebert", "myanimelist")

        /** A source's short name and its score as people know it ("IMDb" "7.8", "RT" "92%"). */
        fun ratingLabel(source: String, value: Double): Pair<String, String>? = when (source) {
            "imdb" -> "IMDb" to "%.1f".format(java.util.Locale.US, value)
            "tomatoes" -> "RT" to "${value.toInt()}%"
            "popcorn", "tomatoesaudience" -> "RT Audience" to "${value.toInt()}%"
            "metacritic" -> "Metacritic" to value.toInt().toString()
            "letterboxd" -> "Letterboxd" to "%.1f".format(java.util.Locale.US, value)
            "trakt" -> "Trakt" to "${value.toInt()}%"
            "rogerebert" -> "Roger Ebert" to "%.1f".format(java.util.Locale.US, value).removeSuffix(".0") + "/4"
            "myanimelist" -> "MAL" to "%.2f".format(java.util.Locale.US, value)
            else -> null
        }
    }
}
