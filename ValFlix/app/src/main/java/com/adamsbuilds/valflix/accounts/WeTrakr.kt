package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.HttpResult
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.RateGuard
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.core.urlEncode
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * WeTrakr (wetrakr.com), signed in with a device code (a code on the TV, approved on the phone; the QR
 * code opens the approval page). History, resume points, Continue Watching, Next Episode, the
 * Watchlist ("Planning"), ratings and lists, all by TMDb id. (WeTrakr's recommendations aren't part of its
 * public API: they answer 403 NOT_PUBLIC, so ValFlix doesn't offer a WeTrakr Recommended row.)
 *
 * Built to WeTrakr's API docs (changelog 1.0.7):
 * - Every request carries wetrakr-api-version: 1 and the app's client id (wetrakr-api-key). ValFlix is an
 *   app people install, so it never sends a client secret (WeTrakr's docs: only from a server).
 * - Access tokens last 7 days, refresh tokens 180 and rotate on every use; the old one stops working a
 *   minute later, so renewals go through [SignIn] (sent once, saved at once, resent only inside 45 s).
 * - Limits are per user once signed in (free: 200 reads and 60 writes a minute; VIP many more). ValFlix's
 *   key is a production key, so a VIP member gets VIP limits: [RateGuard] reads WeTrakr's RateLimit
 *   headers and paces to whatever that account is allowed.
 * - "Anything changed?" is /sync/last_activities, asked at most once a minute; the library is only read
 *   again when it moved. Big lists are read as compact pages (5,000 a page, by cursor).
 * - Plan refusals (420 over a free quota, 426 VIP only) are never retried; their message is shown.
 *
 * Some answer shapes aren't spelled out in the docs, so they're read leniently, and the first one of each
 * kind is sampled into the log (keys only where it could hold anything personal).
 */
class WeTrakr(private val prefs: Prefs, private val tmdb: Tmdb) : MetaAccount, DeviceLinkable, WatchTracker, ListService, Rater {
    override val id = "wetrakr"
    override val name = "WeTrakr"
    private val base = "https://api.wetrakr.com/"
    private val clientId get() = prefs.wetrakrClientId
    private val reads = Pacer(0)
    private val writes = Pacer(0)

    override val linked: Boolean get() = prefs.str("wetrakr.token").isNotBlank()
    override fun unlink() {
        prefs.remove("wetrakr.token", "wetrakr.refresh", "wetrakr.expires", "wetrakr.user")
        signIn.forget()
        library.drop(); playing.drop(); planning.drop(); watching.drop()
    }

    override val needsRelink: Boolean get() = linked && signIn.rejected

    private val signIn = SignIn(
        prefs, "wetrakr", "WeTrakr", "wetrakr.token", "wetrakr.refresh", "wetrakr.expires",
        // Seven-day access tokens: renewed a day before they run out.
        earlySec = 24 * 3600L,
        // The old refresh token still works for about a minute after a renewal, so one whose answer was
        // lost may be resent inside 45 seconds; after that ValFlix waits instead of risking a spent code.
        quickRetries = 3, resendWindowMs = 45_000,
        send = { code -> Http.postJsonOnce(base + "oauth/token/refresh", JSONObject().put("refresh_token", code).toString(), headers(auth = false)) },
        values = { o ->
            buildMap {
                put("wetrakr.token", o.optString("access_token"))
                o.str("refresh_token")?.let { put("wetrakr.refresh", it) }
                put("wetrakr.expires", System.currentTimeMillis() / 1000 + o.optLong("expires_in", 7 * 24 * 3600L))
            }
        },
        onGone = { unlink() },
    )

    private fun headers(auth: Boolean = true, idempotent: Boolean = false): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("wetrakr-api-version", "1")
        put("wetrakr-api-key", clientId)
        // Release dates and certifications in the device's own country.
        java.util.Locale.getDefault().country.takeIf { it.length == 2 }?.let { put("wetrakr-api-country", it.uppercase()) }
        if (auth && linked) put("Authorization", "Bearer ${prefs.str("wetrakr.token")}")
        // A write resent after a dropped connection is answered from the first one instead of done twice.
        if (idempotent) put("Idempotency-Key", java.util.UUID.randomUUID().toString())
    }

    /** WeTrakr's error code and message, in either of its two shapes. */
    private fun errorOf(r: HttpResult): String {
        val o = r.obj() ?: return r.body.take(160)
        val e = o.opt("error")
        val code = (e as? JSONObject)?.str("code") ?: e?.toString()?.takeIf { it.isNotBlank() && it != "null" }
        val msg = (e as? JSONObject)?.str("message") ?: o.str("message")
        return listOfNotNull(code, msg).joinToString(": ").ifBlank { r.body.take(160) }
    }

    private fun log(what: String, r: HttpResult) {
        if (r.ok || r.body.contains("signin_expired") || RateGuard.ownPause(r)) return
        // Clearing a resume point that WeTrakr had already closed (marking watched ends the session).
        if (r.code == 404 && r.body.contains("NO_SESSION")) return
        when (r.code) {
            420 -> AppLog.w("wetrakr", "$what -> over the free plan's limit (${errorOf(r)})")
            426 -> AppLog.w("wetrakr", "$what -> VIP only (${errorOf(r)})")
            else -> AppLog.w("wetrakr", "$what -> HTTP ${r.code} ${errorOf(r)}")
        }
    }

    private suspend fun get(path: String): HttpResult =
        signIn.call { reads.call { Http.get(base + path, headers(), timeoutSec = 30) } }.also { log("GET ${path.substringBefore('?')}", it) }

    private suspend fun send(method: String, path: String, body: JSONObject): HttpResult {
        // One key per write, kept across the renewal retry inside [SignIn.call].
        val h = headers(idempotent = true)
        return signIn.call {
            writes.call { Http.postJson(base + path, body.toString(), h + (headers().filterKeys { it == "Authorization" }), method = method) }
        }.also { log("$method $path", it) }
    }

    /** Samples of answer shapes the docs leave open, once a run each. */
    private val sampled = java.util.Collections.synchronizedSet(HashSet<String>())
    private fun sample(kind: String, text: () -> String) {
        if (sampled.add(kind)) AppLog.i("wetrakr", "$kind sample: ${text().take(400)}")
    }

    // ---- Sign-in ----

    override val codeLinking: Boolean get() = clientId.isNotBlank()

    override suspend fun startDeviceLink(): DeviceCode? {
        if (clientId.isBlank()) return null
        val res = Http.postJson(base + "oauth/device/code", JSONObject().put("client_id", clientId).toString(), headers(auth = false))
        val o = res.obj()
        val deviceCode = o?.str("device_code") ?: o?.str("code")
        if (!res.ok || o == null || deviceCode == null) {
            AppLog.w("wetrakr", "device code -> HTTP ${res.code} ${errorOf(res)}")
            return null
        }
        // Which fields came back (not their values), so a log shows whether WeTrakr gives a ready-made QR address.
        AppLog.i("wetrakr", "device code answer has: " + o.keys().asSequence().joinToString())
        val userCode = o.optString("user_code")
        val verify = o.str("verification_url") ?: o.str("verification_uri") ?: "https://wetrakr.com/activate"
        var reason: String? = null
        return DeviceCode(
            userCode = userCode,
            verifyUrl = verify,
            intervalSec = o.optInt("interval", 5).coerceAtLeast(3),
            expiresInSec = o.optInt("expires_in", 600),
            qrUrl = completeUrl(o, userCode, verify, CodeStyle.QUERY),
            failureReason = { reason },
        ) {
            // Sent once per poll: a resent exchange could be answered "already used" (409).
            val body = JSONObject().put("code", deviceCode).put("device_code", deviceCode).put("client_id", clientId)
            val r = Http.postJsonOnce(base + "oauth/device/token", body.toString(), headers(auth = false))
            val err = errorOf(r).lowercase()
            when {
                r.ok && r.obj()?.str("access_token") != null -> {
                    signIn.save(r.obj()!!)
                    PollResult.DONE
                }
                r.code == 400 && err.contains("pending") -> PollResult.PENDING
                r.code == 429 -> if (RateGuard.ownPause(r)) PollResult.PENDING else PollResult.SLOW_DOWN
                r.code == -1 || r.code >= 500 -> PollResult.PENDING
                else -> {
                    reason = when (r.code) {
                        410 -> "The code expired before it was approved. Close this and try again."
                        418 -> "The sign-in was turned down on WeTrakr."
                        409 -> "That code was already used. Close this and try again."
                        404 -> "WeTrakr didn't recognise the code. Close this and try again."
                        423 -> "WeTrakr has switched ValFlix's app off for now (HTTP 423)."
                        401 -> "WeTrakr rejected ValFlix's app (${errorOf(r)})."
                        else -> "WeTrakr returned an error (HTTP ${r.code}: ${errorOf(r)}). Try again."
                    }
                    AppLog.w("wetrakr", "device sign-in stopped: HTTP ${r.code} ${errorOf(r)}")
                    PollResult.FAILED
                }
            }
        }
    }

    /** "adam · VIP" (or Free), from the account and its plan. */
    override suspend fun status(): String? = try {
        readStatus()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // Settings showed only "Linked" with nothing in the log: whatever went wrong is written down now.
        AppLog.w("wetrakr", "account: ${e.javaClass.simpleName} ${e.message.orEmpty().take(120)}")
        prefs.str("wetrakr.user").ifBlank { null }
    }

    private suspend fun readStatus(): String? {
        val r = get("account/settings")
        val acct = r.obj() ?: (r.arr()?.optJSONObject(0)) ?: run {
            AppLog.w("wetrakr", "account: couldn't read it (HTTP ${r.code}, ${r.body.take(60).replace(Regex("[\\w.@-]{3,}"), "…")})")
            return prefs.str("wetrakr.user").ifBlank { null }
        }
        // What the account answer holds (names of fields only), so a log shows where the username is.
        sample("account keys") {
            acct.keys().asSequence().joinToString { k -> acct.optJSONObject(k)?.let { o -> "$k{" + o.keys().asSequence().joinToString(",") + "}" } ?: k }
        }
        val holders = listOfNotNull(acct.optJSONObject("user"), acct.optJSONObject("account"), acct.optJSONObject("profile"), acct.optJSONObject("data"), acct)
        val who = holders.firstNotNullOfOrNull { h -> h.str("username") ?: h.str("user_name") ?: h.str("slug") ?: h.str("display_name") ?: h.str("name") }
            ?: prefs.str("wetrakr.user").ifBlank { null }
            ?: run { AppLog.w("wetrakr", "account: no username in the answer (HTTP ${r.code})"); "Linked" }
        prefs.set("wetrakr.user", who)
        val plan = get("account/plan-usage").obj()
        if (plan != null) sample("plan-usage keys") { plan.keys().asSequence().joinToString() }
        val vip = (listOfNotNull(plan) + holders).firstNotNullOfOrNull { p ->
            val named = (p.opt("plan") as? JSONObject)?.let { it.str("name") ?: it.str("id") ?: it.str("type") } ?: p.str("plan") ?: p.str("tier")
            when {
                p.optBoolean("vip") || p.optBoolean("is_vip") -> true
                named != null -> named.contains("vip", ignoreCase = true)
                p.has("vip") || p.has("is_vip") -> false
                else -> null
            }
        }
        return who + when (vip) { true -> " · VIP"; false -> " · Free"; null -> "" }
    }

    // ---- Reading answers leniently ----

    /** The rows of a list answer: a bare array, or wrapped in items/data/results. */
    private fun rowsOf(r: HttpResult): List<JSONObject>? = r.arr()?.objects() ?: r.obj()?.let { o ->
        (o.optJSONArray("items") ?: o.optJSONArray("data") ?: o.optJSONArray("results"))?.objects()
    }

    private fun JSONObject.int(vararg keys: String): Int? = keys.firstNotNullOfOrNull { k ->
        if (has(k) && !isNull(k)) opt(k)?.toString()?.toDoubleOrNull()?.toInt() else null
    }

    private fun typeOf(o: JSONObject): String = (o.str("type") ?: o.str("media_type")).orEmpty().lowercase()

    /** The TMDb id of the movie or show itself (for an episode: its show's). */
    private fun tmdbOf(o: JSONObject): Int? {
        val t = typeOf(o)
        if (t == "episode" || t == "season") {
            return tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) ?: tmdbIdOf(o.optJSONObject("show_ids"))
        }
        return tmdbIdOf(o.optJSONObject("ids")) ?: o.optJSONObject("movie")?.let { tmdbIdOf(it.optJSONObject("ids")) }
            ?: o.optJSONObject("show")?.let { tmdbIdOf(it.optJSONObject("ids")) }
    }

    /** An episode row's season and number (WeTrakr's own; it follows TMDb's numbering). */
    private fun sxe(o: JSONObject): Pair<Int, Int>? {
        val ep = o.optJSONObject("episode") ?: o
        val s = ep.int("season_number", "season") ?: return null
        val e = ep.int("number", "episode_number") ?: return null
        return s to e
    }

    private fun kindOf(o: JSONObject): MediaType? = when (typeOf(o)) {
        "movie" -> MediaType.MOVIE
        "show", "tv" -> MediaType.TV
        "" -> if (o.has("movie")) MediaType.MOVIE else if (o.has("show")) MediaType.TV else null
        else -> null
    }

    private fun at(o: JSONObject) = timeOf(o, "last_watched_at", "watched_at", "tracked_at", "updated_at", "added_at", "listed_at")

    /**
     * Every row of a compact list (5,000 a page), following WeTrakr's cursor. Null when a page failed:
     * a list cut short would take check marks away.
     */
    private suspend fun compact(path: String): List<JSONObject>? {
        val out = mutableListOf<JSONObject>()
        var after: String? = null
        var pages = 0
        do {
            val sep = if ('?' in path) "&" else "?"
            val r = get(path + sep + "compact=true&limit=5000" + (after?.let { "&after=${it.urlEncode()}" } ?: ""))
            if (!r.ok) return null
            out += rowsOf(r) ?: return null
            after = r.header("x-pagination-next")?.takeIf { it.isNotBlank() }
        } while (after != null && ++pages < 40)
        return out
    }

    /** Every row of a paged list (100 a page), up to [maxPages]. Null when the first page failed. */
    private suspend fun paged(path: String, maxPages: Int = 20): List<JSONObject>? {
        val out = mutableListOf<JSONObject>()
        var page = 1
        while (page <= maxPages) {
            val sep = if ('?' in path) "&" else "?"
            val r = get("$path${sep}limit=100&page=$page")
            if (!r.ok) return if (page == 1) null else out
            val rows = rowsOf(r) ?: return if (page == 1) null else out
            out += rows
            val count = r.header("x-pagination-page-count")?.toIntOrNull() ?: 1
            if (rows.isEmpty() || page >= count) break
            page++
        }
        return out
    }

    // ---- What changed ----

    /**
     * WeTrakr's last activities, asked at most once a minute and shared by everything that reads WeTrakr.
     * journal_visible_until moves on every call, so it's left out of the stamp.
     */
    private val activity = ChangeStamp(60_000L) stamp@{
        if (!linked) return@stamp null
        val o = get("sync/last_activities").obj() ?: return@stamp null
        o.remove("journal_visible_until")
        sample("last activities keys") { o.keys().asSequence().joinToString() }
        "wetrakr:" + o.toString().hashCode()
    }

    override suspend fun activityStamp(): String? = if (linked) activity.current() else null

    // ---- The library ----

    private class Library(val movies: Map<Int, Long>, val episodes: Map<Int, Map<String, Long>>)

    private val library = Cached<Library>(5 * 60_000L, activity)
    private val playing = Cached<List<JSONObject>>(2 * 60_000L, activity)
    private val planning = Cached<List<RowEntry>>(5 * 60_000L, activity)
    private val watching = Cached<List<Int>>(5 * 60_000L, activity)

    private suspend fun lib(): Library? = if (!linked) null else library.get {
        coroutineScope {
            val m = async { compact("sync/tracking/watched/movies") }
            val e = async { compact("sync/tracking/watched/episodes") }
            val movieRows = m.await() ?: return@coroutineScope null
            val episodeRows = e.await() ?: return@coroutineScope null
            movieRows.firstOrNull()?.let { r -> sample("watched movie row") { r.toString() } }
            episodeRows.firstOrNull()?.let { r -> sample("watched episode row") { r.toString() } }
            val movies = HashMap<Int, Long>()
            movieRows.forEach { r -> tmdbIdOf(r.optJSONObject("ids"))?.let { movies[it] = maxOf(movies[it] ?: 0L, at(r)) } }
            val episodes = HashMap<Int, HashMap<String, Long>>()
            episodeRows.forEach { r ->
                val show = tmdbIdOf(r.optJSONObject("show_ids")) ?: tmdbIdOf(r.optJSONObject("show")?.optJSONObject("ids")) ?: return@forEach
                val (s, n) = sxe(r) ?: return@forEach
                val eps = episodes.getOrPut(show) { HashMap() }
                eps["$s:$n"] = maxOf(eps["$s:$n"] ?: 0L, at(r))
            }
            AppLog.i("wetrakr", "library: ${movies.size} movies and ${episodes.values.sumOf { it.size }} episodes of ${episodes.size} shows watched")
            Library(movies, episodes)
        }
    }

    /**
     * After a change ValFlix made. The watchlist too: WeTrakr keeps a title in one list at a time, so marking
     * a planned movie watched takes it off Planning (the row kept showing it until the cache ran out).
     */
    private fun changed() { library.drop(); playing.drop(); watching.drop(); planning.drop() }

    override suspend fun watchedMovieIds(): Set<Int>? = lib()?.movies?.keys

    override val listsWatchedShows: Boolean get() = linked

    override suspend fun watchedShows(): Map<Int, Set<String>>? =
        lib()?.episodes?.mapValues { (_, eps) -> eps.keys.filter { !it.startsWith("0:") }.toSet() }?.filterValues { it.isNotEmpty() }

    override suspend fun showWatchedEpisodes(tmdbId: Int, imdbId: String?): Set<String>? =
        lib()?.episodes?.get(tmdbId)?.keys ?: if (linked) emptySet() else null

    // ---- Resume points ("playing": paused part-way, from scrobbles) ----

    private suspend fun playingRows(): List<JSONObject> = if (!linked) emptyList() else playing.get {
        coroutineScope {
            val m = async { paged("sync/tracking/playing/movies", maxPages = 3) }
            val e = async { paged("sync/tracking/playing/episodes", maxPages = 3) }
            val rows = (m.await() ?: return@coroutineScope null) + (e.await() ?: return@coroutineScope null)
            rows.firstOrNull()?.let { r -> sample("playing row") { r.toString() } }
            rows
        }
    }.orEmpty()

    private fun pctOf(o: JSONObject): Float? {
        val p = o.optJSONObject("playback") ?: o
        return p.optDouble("progress_percent", Double.NaN).takeIf { !it.isNaN() }?.toFloat()
            ?: p.optDouble("progress", Double.NaN).takeIf { !it.isNaN() }?.toFloat()
    }

    private fun playedAt(o: JSONObject) = timeOf(o.optJSONObject("playback") ?: o, "tracked_at", "updated_at").takeIf { it > 0 } ?: at(o)

    private fun isEpisodeRow(o: JSONObject) = typeOf(o) == "episode" || (o.has("show") && sxe(o) != null)

    override suspend fun playbackProgress(): Map<String, Float>? {
        if (!linked) return null
        val out = HashMap<String, Float>()
        playingRows().forEach { o ->
            val id = tmdbOf(o) ?: return@forEach
            val pct = pctOf(o) ?: return@forEach
            if (isEpisodeRow(o)) sxe(o)?.let { (s, e) -> out["e:$id:$s:$e"] = pct } else out["m:$id"] = pct
        }
        return out
    }

    private suspend fun pausedEntries(): List<RowEntry> = playingRows().mapNotNull { o ->
        val id = tmdbOf(o) ?: return@mapNotNull null
        val pct = pctOf(o) ?: return@mapNotNull null
        if (pct < 2f || pct > 92f) return@mapNotNull null
        if (isEpisodeRow(o)) sxe(o)?.let { (s, e) -> RowEntry(MediaType.TV, id, s, e, pct, playedAt(o)) }
        else RowEntry(MediaType.MOVIE, id, progress = pct, at = playedAt(o))
    }

    // ---- Rows ----

    override val rowKinds = setOf(
        RowKind.CONTINUE, RowKind.SHOWS_NEXT, RowKind.MOVIES_IN_PROGRESS, RowKind.MOVIES_RECENT,
        RowKind.SHOWS_RECENT, RowKind.WATCHLIST_MOVIES, RowKind.WATCHLIST_SHOWS,
    )

    /** Shows WeTrakr has as "watching" (some aired episodes still to see), most recently watched first. */
    private suspend fun watchingShows(): List<Int>? = if (!linked) null else watching.get {
        paged("sync/tracking/watching/shows?sort_by=my_last_watched&sort_dir=desc", maxPages = 2)?.mapNotNull { tmdbOf(it) }?.distinct()
    }

    /**
     * The next episode of each show you're watching: the next aired one after the furthest you've seen
     * (WeTrakr's "watching" list says which shows; the episode is worked out like everywhere else in ValFlix).
     */
    private suspend fun nextEpisodes(): List<RowEntry> = coroutineScope {
        val l = lib() ?: return@coroutineScope emptyList()
        val shows = watchingShows()
            ?: l.episodes.entries.sortedByDescending { it.value.values.maxOrNull() ?: 0L }.map { it.key }
        shows.take(40).map { show ->
            async {
                val eps = l.episodes[show].orEmpty()
                val furthest = eps.keys.mapNotNull { k -> k.split(":").let { p -> p.getOrNull(0)?.toIntOrNull()?.let { s -> p.getOrNull(1)?.toIntOrNull()?.let { e -> s to e } } } }
                    .filter { it.first > 0 }.maxWithOrNull(compareBy<Pair<Int, Int>>({ it.first }, { it.second })) ?: return@async null
                val d = runCatching { tmdb.details(MediaType.TV, show) }.getOrNull() ?: return@async null
                val next = runCatching { NextUp.nextAired(d, { n -> tmdb.season(show, n) }, furthest.first, furthest.second) }.getOrNull() ?: return@async null
                if ("${next.season}:${next.number}" in eps) return@async null
                RowEntry(MediaType.TV, show, next.season, next.number, null, eps.values.maxOrNull() ?: 0L)
            }
        }.mapNotNull { it.await() }
    }

    /** The Watchlist: WeTrakr's "Planning" list, in WeTrakr's order. All or nothing. */
    private suspend fun planningEntries(): List<RowEntry> = if (!linked) emptyList() else planning.get {
        coroutineScope {
            val m = async { compact("sync/tracking/planning/movies") }
            val s = async { compact("sync/tracking/planning/shows") }
            val movies = m.await() ?: return@coroutineScope null
            val shows = s.await() ?: return@coroutineScope null
            movies.mapNotNull { r -> tmdbIdOf(r.optJSONObject("ids"))?.let { RowEntry(MediaType.MOVIE, it, at = at(r)) } } +
                shows.mapNotNull { r -> tmdbIdOf(r.optJSONObject("ids"))?.let { RowEntry(MediaType.TV, it, at = at(r)) } }
        }
    }.orEmpty()

    override suspend fun row(kind: RowKind): List<RowEntry>? {
        if (!linked) return null
        return when (kind) {
            RowKind.CONTINUE -> pausedEntries() + nextEpisodes()
            RowKind.SHOWS_NEXT -> pausedEntries().filter { it.type == MediaType.TV } + nextEpisodes()
            RowKind.MOVIES_IN_PROGRESS -> pausedEntries().filter { it.type == MediaType.MOVIE }
            RowKind.MOVIES_RECENT -> lib()?.movies?.map { (id, t) -> RowEntry(MediaType.MOVIE, id, at = t) }?.sortedByDescending { it.at }
            RowKind.SHOWS_RECENT -> lib()?.episodes?.mapNotNull { (show, eps) ->
                // Latest watched; among episodes watched at the same moment (history brought in at once), the furthest.
                val (last, t) = eps.entries.maxWithOrNull(compareBy<Map.Entry<String, Long>>({ it.value },
                    { it.key.substringBefore(':').toIntOrNull() ?: 0 }, { it.key.substringAfter(':').toIntOrNull() ?: 0 })) ?: return@mapNotNull null
                val (s, e) = last.split(":").map { it.toInt() }
                RowEntry(MediaType.TV, show, s, e, null, t)
            }?.sortedByDescending { it.at }
            RowKind.WATCHLIST_MOVIES -> planningEntries().filter { it.type == MediaType.MOVIE }
            RowKind.WATCHLIST_SHOWS -> planningEntries().filter { it.type == MediaType.TV }
            else -> null
        }
    }

    // ---- Writes ----

    /** One movie or show in WeTrakr's batch shape, by TMDb id ("id" would be WeTrakr's own id). */
    private fun item(tmdbId: Int, status: String?, extra: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject().put("ids", JSONObject().put("tmdb", tmdbId)).apply { status?.let { put("status", it) }; extra() }

    private fun batch(type: MediaType, o: JSONObject): JSONObject =
        JSONObject().put(if (type == MediaType.MOVIE) "movies" else "shows", JSONArray().put(o))

    /** A show narrowed to one season, or one episode of it. */
    private fun showPart(tmdbId: Int, status: String, season: Int?, episode: Int?): JSONObject = item(tmdbId, status) {
        if (season != null) put("seasons", JSONArray().put(JSONObject().put("number", season).apply {
            if (episode != null) put("episodes", JSONArray().put(JSONObject().put("number", episode)))
        }))
    }

    private fun anyIn(v: Any?): Boolean = when (v) {
        is JSONArray -> v.length() > 0
        is JSONObject -> v.keys().asSequence().any { anyIn(v.opt(it)) }
        else -> false
    }

    /**
     * Whether a batch write took: an answer can be 200 and still list what it couldn't find (notFound) or
     * do (errored), so those are checked and logged.
     */
    private fun took(what: String, r: HttpResult): Boolean {
        if (!r.ok) return false
        val o = r.obj() ?: return true
        val missing = o.opt("notFound") ?: o.opt("not_found")
        val failed = o.opt("errored")
        if (anyIn(missing) || anyIn(failed)) {
            AppLog.w("wetrakr", "$what: not done for some items · ${o.toString().take(300)}")
            return false
        }
        return true
    }

    override suspend fun markWatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        val body = if (type == MediaType.MOVIE) batch(type, item(tmdbId, "watched")) else batch(type, showPart(tmdbId, "watched", season, episode))
        return took("mark watched", send("POST", "sync/tracking", body)).also { changed() }
    }

    /** Takes every play away (rewatches too), so the title or episode leaves the history, as unwatching means. */
    override suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        val body = if (type == MediaType.MOVIE) batch(type, item(tmdbId, "watched")) else batch(type, showPart(tmdbId, "watched", season, episode))
        return took("mark unwatched", send("POST", "sync/tracking/remove/all", body)).also { changed() }
    }

    /** Drops a paused session (its resume point) without logging a play. */
    override suspend fun clearPlayback(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) {
        if (!linked) return
        val body = scrobbleTarget(type, tmdbId, season, episode)
        val r = send("DELETE", "scrobble/playing", body)
        if (!r.ok && r.code != 404) AppLog.w("wetrakr", "clear resume point -> HTTP ${r.code}")
        playing.drop()
    }

    private fun scrobbleTarget(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): JSONObject {
        val o = JSONObject()
        if (type == MediaType.MOVIE) o.put("movie", JSONObject().put("ids", JSONObject().put("tmdb", tmdbId)))
        else {
            o.put("show", JSONObject().put("ids", JSONObject().put("tmdb", tmdbId)))
            if (season != null && episode != null) o.put("episode", JSONObject().put("season", season).put("number", episode))
        }
        return o
    }

    /**
     * When playback stops. At 80% or more WeTrakr logs the play (scrobble/stop); below that ValFlix opens
     * the session and pauses it at that point, which is WeTrakr's resume point ("playing").
     */
    override suspend fun scrobble(event: WatchEvent): Boolean {
        if (!linked) return false
        if (event.progressPct < 2) return true
        val pct = Math.round(event.progressPct.coerceIn(0.0, 100.0) * 10) / 10.0
        fun body() = scrobbleTarget(event.type, event.tmdbId, event.season, event.episode)
            .put("progress", pct).put("app_version", "ValFlix ${com.adamsbuilds.valflix.BuildConfig.VERSION_NAME}")
        val ok = if (pct >= 80.0) send("POST", "scrobble/stop", body()).ok
        else send("POST", "scrobble/start", body()).ok && send("POST", "scrobble/pause", body()).ok
        changed()
        return ok
    }

    // ---- Watchlist ("Planning") ----

    override val hasWatchlist = true

    override suspend fun inWatchlist(type: MediaType, tmdbId: Int): Boolean? =
        if (!linked) null else planningEntries().any { it.type == type && it.tmdbId == tmdbId }

    override suspend fun addToWatchlist(type: MediaType, tmdbId: Int): Boolean {
        if (!linked) return false
        return took("add to watchlist", send("POST", "sync/tracking", batch(type, item(tmdbId, "planning")))).also { planning.drop() }
    }

    override suspend fun removeFromWatchlist(type: MediaType, tmdbId: Int): Boolean {
        if (!linked) return false
        return took("remove from watchlist", send("POST", "sync/tracking/remove", batch(type, item(tmdbId, "planning")))).also { planning.drop() }
    }

    // ---- Ratings (0 to 10) ----

    override suspend fun rate(type: MediaType, tmdbId: Int, rating: Int?): Boolean {
        if (!linked) return false
        return if (rating == null) took("remove rating", send("POST", "sync/ratings/remove", batch(type, item(tmdbId, null))))
        else took("rate", send("POST", "sync/ratings", batch(type, item(tmdbId, null) { put("rating", rating.coerceIn(0, 10)) })))
    }

    // ---- Lists ----

    override val canLike = false
    override val canCreate = true

    override suspend fun myLists(): List<TraktList> {
        if (!linked) return emptyList()
        val r = get("sync/lists")
        val rows = rowsOf(r) ?: return emptyList()
        rows.firstOrNull()?.let { o -> sample("list keys") { o.keys().asSequence().joinToString() } }
        return rows.mapNotNull { o ->
            val lid = o.str("id") ?: return@mapNotNull null
            val locked = o.optBoolean("locked")
            TraktList(
                o.optString("name").ifBlank { "Untitled list" }, "", "", lid,
                o.int("items_count", "item_count", "items", "count") ?: 0, o.int("likes", "likes_count") ?: 0,
                if (locked) "Locked by WeTrakr's free plan" else o.optString("description"), service = id,
            )
        }
    }

    override suspend fun listItems(user: String, listId: String): List<Ref> {
        if (!linked) return emptyList()
        val rows = paged("sync/lists/${listId.urlEncode()}/items", maxPages = 50) ?: return emptyList()
        return rows.mapNotNull { o -> val t = kindOf(o) ?: return@mapNotNull null; tmdbOf(o)?.let { t to it } }.distinct()
    }

    private fun refusal(r: HttpResult): String = when (r.code) {
        420 -> "WeTrakr's free plan is full here (${errorOf(r)})"
        426 -> "That needs WeTrakr VIP"
        else -> "WeTrakr didn't accept that (${errorOf(r)})"
    }

    override suspend fun addToList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        if (list.description == "Locked by WeTrakr's free plan") return ListResult(false, "That list is locked by WeTrakr's free plan")
        val r = send("POST", "sync/lists/${list.id.urlEncode()}/items", batch(type, item(tmdbId, null)))
        return if (took("add to list", r)) ListResult(true) else ListResult(false, refusal(r))
    }

    override suspend fun removeFromList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        val r = send("POST", "sync/lists/${list.id.urlEncode()}/items/remove", batch(type, item(tmdbId, null)))
        return if (took("remove from list", r)) ListResult(true) else ListResult(false, refusal(r))
    }

    override suspend fun createList(name: String): Pair<ListResult, TraktList?> {
        val r = send("POST", "sync/lists", JSONObject().put("name", name.take(100)).put("privacy", "private"))
        if (!r.ok) return ListResult(false, refusal(r)) to null
        val o = r.obj()
        val lid = o?.str("id") ?: o?.optJSONObject("list")?.str("id")
        val made = lid?.let { TraktList(name, "", "", it, 0, 0, "", service = id) } ?: myLists().firstOrNull { it.name == name }
        return ListResult(made != null, if (made == null) "WeTrakr made the list but didn't say which" else null) to made
    }
}
