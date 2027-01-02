package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.RateGuard
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.core.urlEncode
import com.adamsbuilds.valflix.tmdb.MediaType
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

typealias Ref = Pair<MediaType, Int>

/** A Trakt list: [user] is the owner's slug and [id] the list's Trakt id, which together address it. */
data class TraktList(
    val name: String,
    val user: String,
    val userName: String,
    val id: String,
    val count: Int,
    val likes: Int,
    val description: String,
    /** Which service the list lives on. */
    val service: String = "trakt",
)

/** What just got watched, for scrobbling to linked meta accounts (position and length in ms, 0 when unknown). */
data class WatchEvent(
    val type: MediaType, val tmdbId: Int, val season: Int?, val episode: Int?, val progressPct: Double,
    val positionMs: Long = 0, val durationMs: Long = 0,
)

/** An account linked in Settings › Accounts. What it can do comes from [WatchTracker] and [ListService]. */
interface MetaAccount : Linkable {
    /** Extra named rows that only this account has (MDBList lists). */
    suspend fun shelves(): List<Pair<String, List<Ref>>> = emptyList()
}

/** Titles Trakt found by IMDb number after not knowing the TMDb one (IMDb -> our TMDb id), so its answers match up. */
internal object ImdbOnly {
    private const val KEY = "trakt.imdb_only"
    @Volatile var known: Map<String, Int> = emptyMap()
        private set

    fun load(prefs: Prefs) {
        known = prefs.str(KEY).split(',').mapNotNull { e -> e.split('=').takeIf { it.size == 2 }?.let { (k, v) -> v.toIntOrNull()?.let { k to it } } }.toMap()
    }

    @Synchronized fun add(prefs: Prefs, imdb: String, tmdbId: Int) {
        if (known[imdb] == tmdbId) return
        known = known + (imdb to tmdbId)
        prefs.set(KEY, known.entries.joinToString(",") { "${it.key}=${it.value}" })
    }
}

internal fun tmdbIdOf(ids: JSONObject?): Int? {
    // A title Trakt only knew by its IMDb number: ours for it (Trakt has none, or another one).
    if (ids != null && ImdbOnly.known.isNotEmpty()) ImdbOnly.known[ids.optString("imdb")]?.let { return it }
    if (ids == null || !ids.has("tmdb") || ids.isNull("tmdb")) return null
    return ids.optString("tmdb").toIntOrNull()
}

/**
 * Whether you've started the show in Trakt's [progress]: something was watched, and at least one episode of it
 * counts as seen (or the show was reset for a rewatch).
 */
internal fun startedShow(progress: JSONObject): Boolean {
    if (progress.optString("last_watched_at").let { it.isBlank() || it == "null" }) return false
    val none = progress.has("completed") && progress.optInt("completed", 0) == 0
    return !none || (progress.has("reset_at") && !progress.isNull("reset_at"))
}

/** The episodes ("season:episode") in a list of Trakt history entries. */
internal fun historyEpisodes(history: JSONArray): Set<String> = history.objects().mapNotNull { o ->
    val ep = o.optJSONObject("episode") ?: return@mapNotNull null
    "${ep.optInt("season")}:${ep.optInt("number")}"
}.toSet()

/** ISO time ("2026-11-19T20:00:00.000Z") of the first key that has one, in ms; 0 if none. */
internal fun timeOf(o: JSONObject, vararg keys: String): Long = keys.firstNotNullOfOrNull { k ->
    o.str(k)?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
} ?: 0L

/** "S02E05" -> (2, 5). */
internal fun parseSxE(s: String?): Pair<Int, Int>? {
    val m = Regex("""[Ss](\d+)\s*[Ee](\d+)""").find(s ?: return null) ?: return null
    return m.groupValues[1].toInt() to m.groupValues[2].toInt()
}

// ---------------------------------------------------------------- Trakt

class Trakt(private val prefs: Prefs) : MetaAccount, DeviceLinkable, WatchTracker, ListService, Rater {
    /** Looks up a title's IMDb number (TMDb), for the ones Trakt doesn't know by TMDb's. */
    var imdbOf: (suspend (MediaType, Int) -> String?)? = null
    /** A show's episodes (season to episode) that are out before their official date ([EarlyAir]). */
    var earlyOf: (Int) -> Set<Pair<Int, Int>> = { emptySet() }

    init { ImdbOnly.load(prefs) }

    override val id = "trakt"
    override val name = "Trakt"
    private val api = "https://api.trakt.tv/"
    /** Trakt wants every OAuth call on its auth host now; data calls stay on api.trakt.tv. */
    private val auth = "https://auth.trakt.tv/"

    override val linked: Boolean get() = prefs.str("trakt.token").isNotBlank()
    override fun unlink() {
        prefs.remove("trakt.token", "trakt.refresh", "trakt.expires", "trakt.user", "trakt.client", "trakt.mylists", "trakt.rejected", "trakt.dead")
        // The saved next episodes belong to that account.
        nextShows.clear(); nextCache = null; movieTimes = null
        runCatching { nextShowsFile(prefs).delete(); sweepFile(prefs).delete() }
    }

    private fun headers(withAuth: Boolean = true): Map<String, String> {
        val h = mutableMapOf(
            "Content-Type" to "application/json",
            "trakt-api-version" to "2",
            "trakt-api-key" to prefs.traktClientId,
        )
        if (withAuth && linked) h["Authorization"] = "Bearer ${prefs.str("trakt.token")}"
        return h
    }

    override suspend fun startDeviceLink(): DeviceCode? {
        // Apps made since Oct 2026 only have a Client ID (no secret), which is all the code flow needs.
        if (prefs.traktClientId.isBlank()) return null
        val body = JSONObject().put("client_id", prefs.traktClientId).toString()
        val o = Http.postJson("${auth}oauth/device/code", body, headers(false)).obj() ?: return null
        val code = o.str("device_code") ?: return null
        var reason: String? = null
        return DeviceCode(
            userCode = o.optString("user_code"),
            verifyUrl = o.str("verification_url") ?: "https://trakt.tv/activate",
            intervalSec = o.optInt("interval", 5),
            expiresInSec = o.optInt("expires_in", 600),
            qrUrl = completeUrl(o, o.optString("user_code"), "https://trakt.tv/activate", CodeStyle.PATH),
            failureReason = { reason },
        ) {
            val req = JSONObject()
                .put("code", code)
                .put("client_id", prefs.traktClientId)
            // Older Trakt apps still have a secret; send it only when there is one.
            prefs.traktClientSecret.takeIf { it.isNotBlank() }?.let { req.put("client_secret", it) }
            val res = Http.postJson("${auth}oauth/device/token", req.toString(), headers(false))
            // Trakt's device-token status codes: 400 waiting, 429 slow down, the rest are final.
            when {
                res.ok && res.obj()?.str("access_token") != null -> { save(res.obj()!!); PollResult.DONE }
                res.code == 429 -> if (RateGuard.ownPause(res)) PollResult.PENDING else PollResult.SLOW_DOWN
                res.code == 400 || res.code == -1 -> PollResult.PENDING
                else -> {
                    reason = when (res.code) {
                        418 -> "Trakt refused that account. While ValFlix's Trakt app is in Development, only the app's owner " +
                            "and people on its allow list (developer.trakt.tv › your app) can link. Check which Trakt account " +
                            "the browser you approved in is signed into, then try again."
                        410 -> "The code expired before it was approved. Close this and try again."
                        409 -> "That code was already used. Close this and try again."
                        404 -> "Trakt didn't recognise the code. Close this and try again."
                        401, 403 -> "Trakt rejected ValFlix's Client ID (HTTP ${res.code})."
                        else -> "Trakt returned an error (HTTP ${res.code}). Try again."
                    }
                    PollResult.FAILED
                }
            }
        }
    }

    /** A new sign-in (linked or renewed), on storage at once: the old renewal code is spent now. */
    private fun save(o: JSONObject, linked: Boolean = true) {
        if (linked) SignIn.history(prefs, "Trakt", "linked · code ${SignIn.fingerprint(o.optString("refresh_token"))}")
        prefs.setNow(mapOf(
            "trakt.token" to o.optString("access_token"),
            "trakt.client" to prefs.traktClientId,
            "trakt.refresh" to o.optString("refresh_token"),
            "trakt.expires" to o.optLong("created_at", System.currentTimeMillis() / 1000) + o.optLong("expires_in", 86400),
            "trakt.rejected" to null,
            "trakt.dead" to null,
        ))
        rejectedNow.value = false
    }

    /**
     * Trakt turned this device's sign-in down (HTTP 401) and renewing it didn't help: it has to be
     * linked again (a link made before ValFlix moved to its Production Trakt app, say). Settings and
     * Home say so instead of showing empty rows.
     */
    override val needsRelink: Boolean get() = linked && prefs.bool("trakt.rejected", false)
    val rejectedNow = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val renewLock = kotlinx.coroutines.sync.Mutex()
    @Volatile private var renewTriedAt = 0L

    /**
     * Trakt said this sign-in no longer exists ("invalid_grant"): no renewal can bring it back, so
     * ValFlix stops asking Trakt until it's linked again.
     */
    private val dead: Boolean get() = prefs.bool("trakt.dead", false)

    /** Signed-in calls: a 401 renews the sign-in once and tries again; still refused means relink. */
    private suspend fun authed(call: suspend () -> com.adamsbuilds.valflix.core.HttpResult): com.adamsbuilds.valflix.core.HttpResult {
        // Ended before this version (it stayed linked): unlink it now.
        if (linked && dead) {
            unlink()
            SignIn.alerts.value = SignIn.alerts.value + "Trakt"
            return com.adamsbuilds.valflix.core.HttpResult(401, "")
        }
        var r = call()
        if (r.code == 401 && linked) {
            if (ensureFresh(force = true)) r = call()
            if (r.code == 401) {
                if (!prefs.bool("trakt.rejected", false)) {
                    val made = prefs.str("trakt.client")
                    AppLog.w("trakt", "Trakt refused this device's sign-in and renewing it didn't work: link Trakt again" +
                        if (made.isNotBlank() && made != prefs.traktClientId) " (it was made with an older ValFlix Trakt app)" else "")
                    prefs.set("trakt.rejected", true)
                }
                rejectedNow.value = true
            }
        } else if (r.ok && prefs.bool("trakt.rejected", false)) {
            prefs.remove("trakt.rejected")
            rejectedNow.value = false
        }
        return r
    }

    private suspend fun tGet(url: String, headers: Map<String, String>, timeoutSec: Int? = null) =
        authed { Http.get(url, headers(), timeoutSec) }
    private suspend fun tPost(url: String, json: String, headers: Map<String, String>) =
        authed { Http.postJson(url, json, headers()) }
    private suspend fun tDelete(url: String, headers: Map<String, String>) =
        authed { Http.delete(url, headers()) }

    /**
     * The IMDb id Trakt has for a TMDb title (Trakt often has it before TMDb does). Needs no
     * sign-in, only ValFlix's own Client ID.
     */
    suspend fun imdbFor(isMovie: Boolean, tmdbId: Int): String? {
        val type = if (isMovie) "movie" else "show"
        val res = Http.get("${api}search/tmdb/$tmdbId?type=$type", headers(false))
        val arr = runCatching { org.json.JSONArray(res.body) }.getOrNull() ?: return null
        for (i in 0 until arr.length()) {
            val ids = arr.optJSONObject(i)?.optJSONObject(type)?.optJSONObject("ids") ?: continue
            ids.optString("imdb").takeIf { it.startsWith("tt") }?.let { return it }
        }
        return null
    }

    private val episodeRatingCache = java.util.concurrent.ConcurrentHashMap<Int, Pair<Long, Map<Pair<Int, Int>, Double>>>()

    /**
     * Trakt's score (0–10) for each rated episode of a show (season to episode), for the show page's ratings
     * row when an episode is focused. One look-up per show, kept a day. Needs no sign-in, only ValFlix's Client ID.
     */
    suspend fun episodeRatings(tmdbId: Int): Map<Pair<Int, Int>, Double>? {
        episodeRatingCache[tmdbId]?.takeIf { System.currentTimeMillis() - it.first < 24 * 3_600_000L }?.let { return it.second }
        val found = Http.get("${api}search/tmdb/$tmdbId?type=show", headers(false)).arr() ?: return null
        val traktId = (0 until found.length()).firstNotNullOfOrNull { i ->
            found.optJSONObject(i)?.optJSONObject("show")?.optJSONObject("ids")?.optInt("trakt")?.takeIf { it > 0 }
        } ?: return emptyMap()
        val seasons = Http.get("${api}shows/$traktId/seasons?extended=full,episodes", headers(false)).arr() ?: return null
        val out = HashMap<Pair<Int, Int>, Double>()
        for (i in 0 until seasons.length()) {
            val eps = seasons.optJSONObject(i)?.optJSONArray("episodes") ?: continue
            for (j in 0 until eps.length()) {
                val e = eps.optJSONObject(j) ?: continue
                val r = e.optDouble("rating", 0.0)
                if (r > 0 && e.optInt("votes", 0) > 0) out[e.optInt("season") to e.optInt("number")] = r
            }
        }
        episodeRatingCache[tmdbId] = System.currentTimeMillis() to out
        return out
    }

    /**
     * When each of a show's episodes airs (season to episode -> epoch ms), as Trakt has it: exact times,
     * which TMDb doesn't have. Needs no sign-in, only ValFlix's own Client ID.
     */
    suspend fun airTimes(tmdbId: Int): Map<Pair<Int, Int>, Long>? {
        val found = Http.get("${api}search/tmdb/$tmdbId?type=show&extended=full", headers(false)).arr() ?: return null
        val show = (0 until found.length()).firstNotNullOfOrNull { i ->
            found.optJSONObject(i)?.optJSONObject("show")?.takeIf { (it.optJSONObject("ids")?.optInt("trakt") ?: 0) > 0 }
        } ?: return null
        val traktId = show.optJSONObject("ids")!!.optInt("trakt")
        val zone = runCatching { java.time.ZoneId.of(show.optJSONObject("airs")!!.optString("timezone")) }.getOrElse { java.time.ZoneId.of("America/New_York") }
        val res = Http.get("${api}shows/$traktId/seasons?extended=full,episodes", headers(false))
        val seasons = res.arr() ?: return null
        val out = HashMap<Pair<Int, Int>, Long>()
        var unsure = 0
        for (s in seasons.objects()) {
            val season = s.optInt("number", -1).takeIf { it > 0 } ?: continue
            for (e in s.optJSONArray("episodes")?.objects().orEmpty()) {
                val number = e.optInt("number", -1).takeIf { it > 0 } ?: continue
                val at = e.optString("first_aired").takeIf { it.isNotBlank() && it != "null" } ?: continue
                val time = runCatching { java.time.Instant.parse(at) }.getOrNull() ?: continue
                if (AirTimes.noTimeKnown(time, zone)) unsure++ else out[season to number] = time.toEpochMilli()
            }
        }
        if (unsure > 0) AppLog.i("airtimes", "show $tmdbId: $unsure on Trakt only say midnight ($zone), so just their dates count")
        return out
    }

    /** Waits for a renewal that's under way to finish and be saved (before an update closes ValFlix). */
    suspend fun awaitRenewal() { renewLock.withLock { } }

    /** Renews the sign-in when it's due (or [force]); true when a new one was saved. */
    private suspend fun ensureFresh(force: Boolean = false): Boolean = renewLock.withLock {
        if (!linked || dead) return@withLock false
        val now = System.currentTimeMillis()
        // A renewal that got no clear answer isn't tried again for a minute.
        if (now < renewPausedUntil) return@withLock false
        if (force) {
            // Several calls refused at once: one renewal is enough.
            if (now - renewTriedAt < 60_000) return@withLock renewedRecently
            renewTriedAt = now
        } else if (now / 1000 < prefs.long("trakt.expires") - 600) return@withLock false
        renew()
    }
    @Volatile private var renewedRecently = false

    /**
     * Each renewal code works once: Trakt swaps it for a new one, and a code sent a second time ends
     * the whole sign-in ("session not found"). So it's sent once, never quietly resent, and the new
     * one is saved before anything else. Only when Trakt asks for a redirect address (so it didn't
     * take the code) is it tried again with one.
     */
    // Once sent, the answer is waited for and saved even if the page that asked is left (see SignIn).
    private suspend fun renew(): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { renewOnce() }

    private suspend fun renewOnce(): Boolean {
        val code = prefs.str("trakt.refresh")
        if (code.isBlank()) return false
        var lastError = ""
        for (redirect in listOf(null, "urn:ietf:wg:oauth:2.0:oob")) {
            val body = JSONObject()
                .put("refresh_token", code)
                .put("client_id", prefs.traktClientId)
                .put("grant_type", "refresh_token")
            redirect?.let { body.put("redirect_uri", it) }
            prefs.traktClientSecret.takeIf { it.isNotBlank() }?.let { body.put("client_secret", it) }
            val res = Http.postJsonOnce("${auth}oauth/token", body.toString(), headers(false))
            val o = res.obj()?.takeIf { it.str("access_token") != null }
            if (o != null) {
                save(o, linked = false)
                renewedRecently = true
                AppLog.i("trakt", "sign-in renewed")
                SignIn.history(prefs, "Trakt", "renewed · sent ${SignIn.fingerprint(code)} · got ${SignIn.fingerprint(o.optString("refresh_token"))}")
                return true
            }
            lastError = "HTTP ${res.code} ${res.body.take(120)}"
            if (res.code in 400..401 && res.body.contains("invalid_grant")) {
                // Gone on Trakt's side: no renewal can help, so it's unlinked (Home says so once).
                AppLog.w("trakt", "Trakt ended this sign-in ($lastError): Trakt unlinked, link it again in Settings")
                SignIn.history(prefs, "Trakt", "ended by Trakt (sent ${SignIn.fingerprint(code)}, answer $lastError) · unlinked")
                unlink()
                SignIn.alerts.value = SignIn.alerts.value + "Trakt"
                renewedRecently = false
                return false
            }
            val wantsRedirect = res.code == 400 && res.body.contains("redirect", ignoreCase = true)
            if (!wantsRedirect) break
        }
        // No clear answer (no connection, a timeout, a server error): Trakt may or may not have
        // taken the code, so it isn't sent again for a minute.
        renewPausedUntil = System.currentTimeMillis() + 60_000
        AppLog.w("trakt", "couldn't renew the sign-in: $lastError (trying again in a minute)")
        renewedRecently = false
        return false
    }
    @Volatile private var renewPausedUntil = 0L

    override suspend fun status(): String? {
        ensureFresh()
        val o = tGet("${api}users/settings", headers()).obj() ?: return null
        val user = o.optJSONObject("user")
        return user?.str("name") ?: user?.optString("username")
    }

    private suspend fun listEntries(path: String, timeKey: String = "listed_at", paged: Boolean = false, perPage: Int = 1000, maxPages: Int = 40): List<RowEntry> =
        (if (paged) allPages(path, perPage, maxPages) else tGet("$api$path", headers()).arr())?.objects().orEmpty().mapNotNull { o ->
            val at = timeOf(o, timeKey)
            o.optJSONObject("movie")?.let { m -> tmdbIdOf(m.optJSONObject("ids"))?.let { RowEntry(MediaType.MOVIE, it, at = at) } }
                ?: o.optJSONObject("show")?.let { sh -> tmdbIdOf(sh.optJSONObject("ids"))?.let { RowEntry(MediaType.TV, it, at = at) } }
                // Recommendations come back as bare movie/show objects.
                ?: tmdbIdOf(o.optJSONObject("ids"))?.let { RowEntry(if (path.contains("shows")) MediaType.TV else MediaType.MOVIE, it) }
        }

    /**
     * Part-watched movies/episodes Trakt is holding a resume point for. A movie finished since it was paused is
     * left out (Trakt can keep the old spot); a rewatch, paused after it was last watched, stays.
     */
    private suspend fun pausedEntries(path: String): List<RowEntry> {
        val all = pausedAll(path)
        if (all.none { it.type == MediaType.MOVIE }) return all
        if (movieTimes == null) runCatching { watchedMovieIds() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        val times = movieTimes ?: return all
        return all.filterNot { e -> e.type == MediaType.MOVIE && (times[e.tmdbId] ?: 0L).let { it > 0 && it >= e.at } }
    }

    private suspend fun pausedAll(path: String): List<RowEntry> =
        tGet("$api$path", headers()).arr()?.objects().orEmpty().mapNotNull { o ->
            val pct = o.optDouble("progress", 0.0).toFloat()
            if (pct < 2f || pct > 92f) return@mapNotNull null
            val at = timeOf(o, "paused_at")
            when (o.optString("type")) {
                "movie" -> tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))?.let { RowEntry(MediaType.MOVIE, it, progress = pct, at = at) }
                "episode" -> {
                    val show = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) ?: return@mapNotNull null
                    val ep = o.optJSONObject("episode") ?: return@mapNotNull null
                    RowEntry(MediaType.TV, show, ep.optInt("season"), ep.optInt("number"), pct, at)
                }
                else -> null
            }
        }

    companion object {
        /** Watched movies (TMDb id) and when each was last watched, from the last read of the watched list. */
        @Volatile private var movieTimes: Map<Int, Long>? = null

        /**
         * Next episodes (one Trakt call per show, ~5 s for 30 shows at Trakt's request pace), with the
         * activity stamp they were worked out at. Kept while Trakt reports nothing new watched or hidden,
         * up to an hour (so episodes that have just aired turn up). Dropped when something was watched here.
         */
        @Volatile private var nextCache: Triple<Long, String?, List<RowEntry>>? = null

        /** Something was just watched or marked: ask Trakt again next time. */
        private val nextLock = kotlinx.coroutines.sync.Mutex()
        fun dropNextCache() { nextCache = null }

        /**
         * Shows watched or marked in ValFlix since their next episode was worked out: asked again whatever
         * Trakt's last-watched time says (right after a mark it can still give the old one, and a caught-up
         * show stayed in Next Episode and Continue Watching with the episode just marked).
         */
        private val staleNext: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /**
         * Episodes that aired lately for your shows (Trakt's "my shows" calendar, the last ~99 days): each show's
         * newest one, by Trakt show id. Kept 6 hours. With it, a show you'd caught up on long ago whose new
         * season is out is asked about too, not only your 30 most recently watched.
         */
        @Volatile private var airedCache: Pair<Long, Map<Int, Long>>? = null
        fun nextChanged(tmdbId: Int) { staleNext += tmdbId; nextCache = null }

        /**
         * Each show's next episode as last worked out, with the show's last-watched time then. A show
         * whose last-watched time hasn't changed isn't asked again, so after watching one episode only
         * that show is re-read, not all 30 (~1 s instead of ~5 s back on Home or TV Shows). Saved on the
         * device, so the first load after starting ValFlix is quick too. A show with a next episode keeps
         * it for a day (it only changes when you watch); one you're caught up on is asked again after an
         * hour (a new episode may have aired).
         */
        private val nextShows = java.util.concurrent.ConcurrentHashMap<Int, Triple<String, Long, RowEntry?>>()
        @Volatile private var nextShowsLoaded = false

        private fun nextShowsFile(prefs: Prefs) = java.io.File(prefs.filesDir, "trakt_next.json")

        /**
         * The weekly sweep: once a week, in the background, every watched show beyond the 30 most recent is
         * asked about (a few at a time, slowly), so a new season that came out longer ago than the calendar
         * reaches is found too. What it finds is kept with the others above, and a show kept with a next
         * episode stays in the rows (asked again daily) until you're caught up on it, drop it or hide it.
         */
        private fun sweepFile(prefs: Prefs) = java.io.File(prefs.filesDir, "trakt_sweep")
        @Volatile private var sweeping = false
        /** Trakt's list of the shows you're continuing, and its general one (also has watchlist shows): see [upNext]. */
        private const val CONTINUE_LIST = "sync/progress/up_next_nitro?intent=continue"
        private const val UP_NEXT_LIST = "sync/progress/up_next"
        /** The ones Trakt refused to this app: not asked again this run. */
        private val upNextRefused: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        private val sampledUpNext: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        /** Set by the rows: called when the weekly check found next episodes, so rows on screen reload. */
        @Volatile var onNextFound: (() -> Unit)? = null
        private val sweepScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

        private fun loadNextShows(prefs: Prefs) {
            if (nextShowsLoaded) return
            nextShowsLoaded = true
            runCatching {
                val a = org.json.JSONArray(nextShowsFile(prefs).takeIf { it.exists() }?.readText() ?: return)
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    val entry = if (o.has("s")) RowEntry(MediaType.TV, o.optInt("tmdb"), o.optInt("s"), o.optInt("e"), null, o.optLong("at")) else null
                    nextShows[o.optInt("trakt")] = Triple(o.optString("lw"), o.optLong("asked"), entry)
                }
            }
        }

        private fun saveNextShows(prefs: Prefs) = runCatching {
            val a = org.json.JSONArray()
            nextShows.forEach { (trakt, v) ->
                val (lw, asked, entry) = v
                val o = JSONObject().put("trakt", trakt).put("lw", lw).put("asked", asked)
                entry?.let { o.put("tmdb", it.tmdbId).put("s", it.season).put("e", it.episode).put("at", it.at) }
                a.put(o)
            }
            nextShowsFile(prefs).writeText(a.toString())
        }
    }

    /**
     * Every page of a Trakt list answer. Trakt now sends watched history, playback, watchlists and the
     * like a page at a time (asked without pages it returns only the first 100), so this follows its
     * page count until it has everything.
     */
    private suspend fun allPages(path: String, perPage: Int = 1000, maxPages: Int = 40, uniqueBy: ((JSONObject) -> Any?)? = null): JSONArray? {
        val out = JSONArray()
        var page = 1
        var itemCount: Int? = null
        while (page <= maxPages) {
            val r = tGet("$api$path${if ('?' in path) "&" else "?"}page=$page&limit=$perPage", headers(), timeoutSec = 30)
            // Every page or none: a list cut short (Trakt refused page 5 of 11) would look complete and
            // take check marks away, so a missing page fails the whole list and the last good one is kept.
            val arr = r.arr() ?: run {
                if (!r.ok) com.adamsbuilds.valflix.core.AppLog.w("trakt", "GET ${path.substringBefore('?')} page $page -> HTTP ${r.code} ${r.body.take(120)}")
                return null
            }
            for (i in 0 until arr.length()) out.put(arr.get(i))
            r.header("x-pagination-item-count")?.toIntOrNull()?.let { itemCount = it }
            val pages = r.header("x-pagination-page-count")?.toIntOrNull() ?: break
            if (page >= pages || arr.length() == 0) break
            page++
        }
        // Read a page at a time, a list can come back with some entries twice and others missing (Trakt's
        // order shifting between pages): a show then looked unwatched, and a sync check offered all its
        // episodes back to Trakt. Such a read counts as failed, so the last good one is kept.
        if (uniqueBy != null && page > 1) {
            val keys = out.objects().mapNotNull(uniqueBy)
            val distinct = keys.toSet().size
            val expected = itemCount
            if (distinct < keys.size || (expected != null && distinct < expected)) {
                com.adamsbuilds.valflix.core.AppLog.w("trakt", "GET ${path.substringBefore('?')}: ${keys.size} entries over $page pages, " +
                    "$distinct different${expected?.let { " (Trakt says $it)" } ?: ""}: pages overlapped, read not used")
                return null
            }
        }
        return out
    }

    /** Whether anything was watched or hidden on Trakt since: its last activities, asked at most once a minute. */
    private val nextStamp = ChangeStamp(60_000L) stamp@{
        val o = lastActivities() ?: return@stamp null
        listOf(o.optJSONObject("episodes")?.str("watched_at"), o.optJSONObject("shows")?.str("hidden_at"),
            o.optJSONObject("seasons")?.str("hidden_at")).joinToString("|") { it ?: "-" }
    }

    /**
     * The next episode of the shows you're continuing, newest watched first: Trakt's own list of just those
     * (GET sync/progress/up_next_nitro?intent=continue). If Trakt won't give that one, its general Up Next
     * (sync/progress/up_next), which also holds watchlist shows you haven't started: those are left out here.
     * Null when neither can be read (then it's worked out show by show). A list Trakt refuses
     * (400/403/404/405/422/501) isn't asked for again until the app restarts.
     */
    private suspend fun upNext(hidden: Set<Int>): List<RowEntry>? {
        val continuing = readUpNext(CONTINUE_LIST, "Continue list", hidden)?.takeIf { it.isNotEmpty() }
        return continuing ?: readUpNext(UP_NEXT_LIST, "Up Next", hidden)
    }

    /** One of Trakt's Up Next lists ([path]), every page: see [upNext]. */
    private suspend fun readUpNext(path: String, label: String, hidden: Set<Int>): List<RowEntry>? {
        if (path in upNextRefused) return null
        val started = System.currentTimeMillis()
        val out = mutableListOf<RowEntry>()
        var unstarted = 0
        var page = 1
        while (page <= 10) {
            val r = tGet("$api$path${if ('?' in path) "&" else "?"}page=$page&limit=100", headers(), timeoutSec = 30)
            if (r.code in listOf(400, 401, 403, 404, 405, 422, 501)) {
                if (r.code != 401) upNextRefused += path
                AppLog.i("trakt", "$label: Trakt didn't give it (${r.code})")
                return null
            }
            val items = r.arr()?.objects()
            if (items == null) {
                AppLog.w("trakt", "$label: couldn't read page $page (${r.code})")
                return null
            }
            if (page == 1 && items.isNotEmpty() && sampledUpNext.add(path)) {
                AppLog.i("trakt", "$label sample: " + items.first().optJSONObject("progress").toString().take(400))
            }
            items.forEach { o ->
                val tmdb = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) ?: return@forEach
                if (tmdb in hidden) return@forEach
                val p = o.optJSONObject("progress") ?: return@forEach
                val next = p.optJSONObject("next_episode") ?: return@forEach
                // Not started (S1 E1, from the watchlist): not a next episode.
                if (!startedShow(p)) {
                    if (unstarted++ == 0) AppLog.i("trakt", "$label: not started, left out: show $tmdb " + p.toString().take(300))
                    return@forEach
                }
                out += RowEntry(MediaType.TV, tmdb, next.optInt("season"), next.optInt("number"), null, isoToMs(p.optString("last_watched_at")))
            }
            // Trakt says how many pages there are (it may give fewer than 100 a page).
            val pages = r.header("x-pagination-page-count")?.toIntOrNull()
            if (items.isEmpty() || (if (pages != null) page >= pages else items.size < 100)) break
            page++
        }
        // Nothing left of a list that wasn't empty: not read right, so not used.
        if (out.isEmpty() && unstarted > 0) return null
        val list = out.distinctBy { it.tmdbId }.sortedByDescending { it.at }
        AppLog.i("trakt", "next episodes: ${list.size} from Trakt's $label (" + (if (unstarted > 0) "$unstarted not started left out, " else "") + "$page page${if (page == 1) "" else "s"}, ${System.currentTimeMillis() - started} ms)")
        return list
    }

    /** See [airedCache]: three 33-day calendar pages (Trakt's most), up to now. */
    private suspend fun airedLately(): Map<Int, Long> {
        airedCache?.let { (at, m) -> if (System.currentTimeMillis() - at < 6 * 3_600_000L) return m }
        val now = System.currentTimeMillis()
        val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
        val out = HashMap<Int, Long>()
        var ok = false
        for (i in 3 downTo 1) {
            val start = today.minusDays(33L * i - 1)
            val r = tGet("${api}calendars/my/shows/$start/33", headers())
            val items = r.arr()?.objects() ?: continue
            ok = true
            items.forEach { o ->
                val id = o.optJSONObject("show")?.optJSONObject("ids")?.optInt("trakt") ?: return@forEach
                if (o.optJSONObject("episode")?.optInt("season", 0) == 0) return@forEach
                val t = isoToMs(o.optString("first_aired"))
                if (t in 1..now && t > (out[id] ?: 0L)) out[id] = t
            }
        }
        if (ok) airedCache = now to out
        return out
    }

    /** Shows hidden from progress or dropped on Trakt, as of the last look (see [nextEpisodes]). */
    @Volatile private var hiddenNow: Set<Int> = emptySet()
    override fun hiddenShows(): Set<Int> = hiddenNow

    /** Continue Watching and Next Episode both need these and load side by side: one reads, the other gets that answer. */
    private suspend fun nextEpisodes(): List<RowEntry> = nextLock.withLock { readNextEpisodes() }

    private suspend fun readNextEpisodes(): List<RowEntry> {
        val stamp = nextStamp.current()
        nextCache?.let { (at, was, list) ->
            val age = System.currentTimeMillis() - at
            if (age < 90_000 || (stamp != null && stamp == was && age < 3_600_000L)) return list
        }
        // Hidden from progress (Trakt's older way) and dropped (its current one): both left out.
        val hidden = allPages("users/hidden/progress_watched?type=show", perPage = 250)?.objects().orEmpty()
            .mapNotNull { tmdbIdOf(it.optJSONObject("show")?.optJSONObject("ids")) }.toSet() +
            droppedKeys().orEmpty().mapNotNull { it.removePrefix("t:").toIntOrNull() }
        hiddenNow = hidden
        // Trakt's own Up Next (its newer API): one list, as Trakt's site has it. Worked out here only when
        // Trakt doesn't give it (not open to this app, or it failed).
        upNext(hidden)?.let { list ->
            nextCache = Triple(System.currentTimeMillis(), stamp, list)
            return list
        }
        val watched = allPages("sync/watched/shows?extended=noseasons")?.objects() ?: return emptyList()
        val aired = airedLately()
        // Your 30 most recently watched shows, and any older one with an episode out since you last watched it.
        val recent = watched.sortedByDescending { it.optString("last_watched_at") }
        loadNextShows(prefs)
        fun traktOf(o: JSONObject) = o.optJSONObject("show")?.optJSONObject("ids")?.optInt("trakt") ?: 0
        val newSince = recent.drop(30).filter { o ->
            val t = aired[traktOf(o)] ?: return@filter false
            t > isoToMs(o.optString("last_watched_at"))
        }
        // Older shows already found with a next episode (by the calendar earlier, or the weekly sweep): kept
        // until you're caught up, so they don't drop out when the release leaves the calendar's reach.
        val kept = recent.drop(30).filter { o -> o !in newSince && nextShows[traktOf(o)]?.third != null }
        maybeSweep(recent.drop(30), hidden)
        val gate = Semaphore(6)
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val started = System.currentTimeMillis()
        val out = coroutineScope {
            (recent.take(30) + newSince + kept).map { o ->
                async {
                    val ids = o.optJSONObject("show")?.optJSONObject("ids") ?: return@async null
                    val tmdb = tmdbIdOf(ids) ?: return@async null
                    if (tmdb in hidden) return@async null
                    val traktId = ids.optInt("trakt")
                    // With the play count, so a mark that leaves the last-watched time as it was still counts as a change.
                    val lastWatched = o.optString("last_watched_at") + "|" + o.optInt("plays")
                    // Nothing new watched in this show since it was last worked out: reuse it.
                    if (staleNext.remove(tmdb)) nextShows.remove(traktId)
                    nextShows[traktId]?.let { (was, at, entry) ->
                        val keep = if (entry != null) 24 * 3_600_000L else 3_600_000L
                        if (was == lastWatched && System.currentTimeMillis() - at < keep) return@async entry
                    }
                    val p = gate.withPermit {
                        asked.incrementAndGet()
                        tGet("${api}shows/$traktId/progress/watched?hidden=false&specials=false", headers()).obj()
                    } ?: return@async null
                    val entry = p.optJSONObject("next_episode")?.let { next ->
                        RowEntry(MediaType.TV, tmdb, next.optInt("season"), next.optInt("number"), null, timeOf(o, "last_watched_at"))
                    }
                    nextShows[traktId] = Triple(lastWatched, System.currentTimeMillis(), entry)
                    entry
                }
            }.mapNotNull { it.await() }
        }
        com.adamsbuilds.valflix.core.AppLog.i("trakt", "next episodes: ${asked.get()} of ${minOf(watched.size, 30) + newSince.size + kept.size} shows asked" +
            (if (newSince.isNotEmpty()) " · ${newSince.size} older with new episodes out" else "") +
            (if (kept.isNotEmpty()) " · ${kept.size} older kept from before" else "") + " (${System.currentTimeMillis() - started} ms)")
        nextCache = Triple(System.currentTimeMillis(), stamp, out)
        if (asked.get() > 0) saveNextShows(prefs)
        return out
    }

    /** Starts the weekly sweep (see [sweepFile]) when it's due; the rows don't wait for it. */
    private fun maybeSweep(older: List<JSONObject>, hidden: Set<Int>) {
        if (sweeping || older.isEmpty()) return
        val last = runCatching { sweepFile(prefs).takeIf { it.exists() }?.readText()?.trim()?.toLong() }.getOrNull() ?: 0L
        if (System.currentTimeMillis() - last < 7 * 24 * 3_600_000L) return
        sweeping = true
        sweepScope.launch {
            val started = System.currentTimeMillis()
            var asked = 0
            var found = 0
            var failed = 0
            try {
                for (o in older) {
                    val ids = o.optJSONObject("show")?.optJSONObject("ids") ?: continue
                    val tmdb = tmdbIdOf(ids) ?: continue
                    if (tmdb in hidden) continue
                    val traktId = ids.optInt("trakt")
                    val lastWatched = o.optString("last_watched_at") + "|" + o.optInt("plays")
                    // Asked lately already (it's in the rows): nothing to learn.
                    val prev = nextShows[traktId]
                    if (prev != null && prev.first == lastWatched && System.currentTimeMillis() - prev.second < 24 * 3_600_000L) continue
                    val r = tGet("${api}shows/$traktId/progress/watched?hidden=false&specials=false", headers())
                    asked++
                    val p = r.obj()
                    if (p == null) { if (++failed >= 5) break; continue }
                    val entry = p.optJSONObject("next_episode")?.let { next ->
                        RowEntry(MediaType.TV, tmdb, next.optInt("season"), next.optInt("number"), null, timeOf(o, "last_watched_at"))
                    }
                    if (entry != null) found++
                    nextShows[traktId] = Triple(lastWatched, System.currentTimeMillis(), entry)
                    // Gentle on Trakt: about two shows a second.
                    kotlinx.coroutines.delay(500)
                }
                saveNextShows(prefs)
                // Only counted as done when it got through; cut short, it tries again next time.
                if (failed < 5) runCatching { sweepFile(prefs).writeText(System.currentTimeMillis().toString()) }
                if (found > 0) {
                    nextCache = null
                    onNextFound?.let { cb -> withContext(Dispatchers.Main) { runCatching { cb() } } }
                }
                AppLog.i("trakt", "weekly check of older shows: $asked asked, $found with a next episode" +
                    (if (failed >= 5) ", stopped early (Trakt didn't answer)" else "") + " (${(System.currentTimeMillis() - started) / 1000} s)")
            } finally {
                sweeping = false
            }
        }
    }

    override val rowKinds: Set<RowKind> = RowKind.entries.toSet()

    override suspend fun row(kind: RowKind): List<RowEntry>? {
        if (!linked) return null
        ensureFresh()
        return when (kind) {
            // Paused movies/episodes, plus the next episode of shows you're part-way through.
            RowKind.CONTINUE -> pausedEntries("sync/playback?limit=60") + nextEpisodes()
            RowKind.MOVIES_IN_PROGRESS -> pausedEntries("sync/playback/movies?limit=60")
            // A show's paused episode wins over "next" because it's the more recent of the two.
            RowKind.SHOWS_NEXT -> pausedEntries("sync/playback/episodes?limit=60") + nextEpisodes()
            RowKind.MOVIES_RECENT -> listEntries("sync/history/movies?limit=60", "watched_at")
            RowKind.SHOWS_RECENT -> tGet("${api}sync/history/shows?limit=150", headers()).arr()?.objects().orEmpty().mapNotNull { o ->
                val show = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) ?: return@mapNotNull null
                val ep = o.optJSONObject("episode")
                RowEntry(MediaType.TV, show, ep?.optInt("season"), ep?.optInt("number"), null, timeOf(o, "watched_at"))
            }
            RowKind.WATCHLIST_MOVIES -> listEntries("sync/watchlist/movies/added?limit=60")
            RowKind.WATCHLIST_SHOWS -> listEntries("sync/watchlist/shows/added?limit=60")
            RowKind.RECOMMENDED_MOVIES -> listEntries("recommendations/movies?limit=30&ignore_collected=true")
            RowKind.RECOMMENDED_SHOWS -> listEntries("recommendations/shows?limit=30&ignore_collected=true")
            RowKind.COLLECTION_MOVIES -> listEntries("sync/collection/movies", "collected_at", paged = true)
            RowKind.COLLECTION_SHOWS -> listEntries("sync/collection/shows", "last_collected_at", paged = true)
        }
    }

    /** The whole of a row, every page of it, for scrolling past the first batch. */
    override suspend fun rowAll(kind: RowKind): List<RowEntry>? {
        if (!linked) return null
        ensureFresh()
        return when (kind) {
            RowKind.MOVIES_RECENT -> listEntries("sync/history/movies", "watched_at", paged = true, perPage = 100, maxPages = 20)
            RowKind.SHOWS_RECENT -> (allPages("sync/history/shows", perPage = 100, maxPages = 30)?.objects().orEmpty()).mapNotNull { o ->
                val show = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) ?: return@mapNotNull null
                val ep = o.optJSONObject("episode")
                RowEntry(MediaType.TV, show, ep?.optInt("season"), ep?.optInt("number"), null, timeOf(o, "watched_at"))
            }
            RowKind.WATCHLIST_MOVIES -> listEntries("sync/watchlist/movies/added", paged = true, perPage = 100)
            RowKind.WATCHLIST_SHOWS -> listEntries("sync/watchlist/shows/added", paged = true, perPage = 100)
            // Trakt gives at most 100 recommendations.
            RowKind.RECOMMENDED_MOVIES -> listEntries("recommendations/movies?limit=100&ignore_collected=true")
            RowKind.RECOMMENDED_SHOWS -> listEntries("recommendations/shows?limit=100&ignore_collected=true")
            else -> row(kind)
        }
    }

    /**
     * When anything was last watched or paused on Trakt (movies and episodes). Unchanged means the
     * watched lists and resume points are as they were, so they needn't be fetched again.
     */
    /** Trakt's last activities, kept a few seconds (the activity stamp and the part stamps both read it). */
    @Volatile private var activities: Pair<Long, JSONObject>? = null
    private suspend fun lastActivities(): JSONObject? {
        activities?.takeIf { System.currentTimeMillis() - it.first < 5_000L }?.let { return it.second }
        return tGet("${api}sync/last_activities", headers()).obj()?.also { activities = System.currentTimeMillis() to it }
    }

    override suspend fun partStamps(): Map<String, String>? {
        if (!linked) return null
        ensureFresh()
        val o = lastActivities() ?: return null
        val m = o.optJSONObject("movies") ?: return null
        val e = o.optJSONObject("episodes") ?: return null
        fun j(vararg v: String?) = v.joinToString("|") { it ?: "-" }
        return mapOf(
            "movies" to j(m.str("watched_at")),
            // Finishing something takes it off the resume list too.
            "playback" to j(m.str("paused_at"), e.str("paused_at"), m.str("watched_at"), e.str("watched_at")),
            "shows" to j(e.str("watched_at"), o.optJSONObject("shows")?.str("hidden_at")),
        )
    }

    override suspend fun activityStamp(): String? {
        if (!linked) return null
        ensureFresh()
        val o = lastActivities() ?: return null
        val m = o.optJSONObject("movies") ?: return null
        val e = o.optJSONObject("episodes") ?: return null
        val sh = o.optJSONObject("shows")
        val lists = o.optJSONObject("lists")
        // Watchlist and list edits count too, so a change made on the website reloads those rows.
        return listOf(m.str("watched_at"), m.str("paused_at"), e.str("watched_at"), e.str("paused_at"),
            m.str("watchlisted_at"), sh?.str("watchlisted_at"), lists?.str("updated_at")).joinToString("|") { it ?: "-" }
    }

    // ---- Lists: yours, the ones you liked, and anyone's public lists ----

    private fun parseList(o: JSONObject?): TraktList? {
        o ?: return null
        val ids = o.optJSONObject("ids") ?: return null
        val user = o.optJSONObject("user")
        val userSlug = user?.optJSONObject("ids")?.str("slug") ?: user?.str("username") ?: return null
        val listId = ids.str("trakt") ?: ids.str("slug") ?: return null
        return TraktList(
            name = o.optString("name").ifBlank { "Untitled list" },
            user = userSlug,
            userName = user?.str("name") ?: user?.str("username") ?: userSlug,
            id = listId,
            count = o.optInt("item_count", 0),
            likes = o.optInt("likes", 0),
            description = o.optString("description").takeIf { it != "null" }.orEmpty(),
        )
    }

    /** Your own Trakt lists (also remembered, so Settings › Appearance › Rows can offer each one by name). */
    override suspend fun myLists(): List<TraktList> {
        if (!linked) return emptyList()
        ensureFresh()
        val arr = tGet("${api}users/me/lists", headers()).arr() ?: return cachedMyLists()
        val lists = arr.objects().mapNotNull { parseList(it) }
        prefs.set("trakt.mylists", lists.joinToString("\n") { listOf(it.user, it.id, it.name.replace("\n", " "), it.count).joinToString("\t") })
        return lists
    }

    override val canLike = true
    override val canCreate = true

    private fun itemsBody(type: MediaType, tmdbId: Int): String {
        val key = if (type == MediaType.MOVIE) "movies" else "shows"
        return JSONObject().put(key, JSONArray().put(JSONObject().put("ids", JSONObject().put("tmdb", tmdbId)))).toString()
    }

    /** Trakt's reason for refusing (420 = the account's list limits). */
    private fun refusal(code: Int): String = when (code) {
        420 -> "Trakt says this account has reached its list limit"
        401, 403 -> "Trakt didn't allow that. Try linking Trakt again"
        404 -> "Trakt couldn't find that list"
        else -> "Trakt didn't accept that (error $code)"
    }

    override suspend fun addToList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        if (!linked) return ListResult(false, "Link Trakt first")
        ensureFresh()
        val r = tPost("${api}users/me/lists/${list.id.urlEncode()}/items", itemsBody(type, tmdbId), headers())
        return if (r.ok) ListResult(true) else ListResult(false, refusal(r.code))
    }

    override suspend fun removeFromList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        if (!linked) return ListResult(false, "Link Trakt first")
        ensureFresh()
        val r = tPost("${api}users/me/lists/${list.id.urlEncode()}/items/remove", itemsBody(type, tmdbId), headers())
        return if (r.ok) ListResult(true) else ListResult(false, refusal(r.code))
    }

    override suspend fun createList(name: String): Pair<ListResult, TraktList?> {
        if (!linked) return ListResult(false, "Link Trakt first") to null
        ensureFresh()
        val body = JSONObject().put("name", name).put("privacy", "private").toString()
        val r = tPost("${api}users/me/lists", body, headers())
        if (!r.ok) return ListResult(false, refusal(r.code)) to null
        val list = parseList(r.obj())
        // Refresh the saved copy of your lists, so the new one shows everywhere straight away.
        runCatching { myLists() }
        return ListResult(list != null, if (list == null) "Trakt made the list but didn't say which" else null) to list
    }

    override suspend fun like(list: TraktList): ListResult {
        if (!linked) return ListResult(false, "Link Trakt first")
        ensureFresh()
        val r = tPost("${api}users/${list.user.urlEncode()}/lists/${list.id.urlEncode()}/like", "{}", headers())
        return if (r.ok) ListResult(true) else ListResult(false, refusal(r.code))
    }

    override suspend fun unlike(list: TraktList): ListResult {
        if (!linked) return ListResult(false, "Link Trakt first")
        ensureFresh()
        val r = tDelete("${api}users/${list.user.urlEncode()}/lists/${list.id.urlEncode()}/like", headers())
        return if (r.ok) ListResult(true) else ListResult(false, refusal(r.code))
    }

    /** Your lists as last seen (name, owner and id only). */
    fun cachedMyLists(): List<TraktList> = prefs.str("trakt.mylists").lines().mapNotNull { line ->
        val p = line.split("\t")
        if (p.size < 3) null else TraktList(p[2], p[0], p[0], p[1], p.getOrNull(3)?.toIntOrNull() ?: 0, 0, "")
    }

    /** Lists you liked on Trakt. */
    override suspend fun likedLists(): List<TraktList> {
        if (!linked) return emptyList()
        ensureFresh()
        return tGet("${api}users/likes/lists?limit=50", headers()).arr()?.objects().orEmpty().mapNotNull { parseList(it.optJSONObject("list")) }
    }

    /** Public Trakt lists matching [query] (works without linking Trakt). */
    override suspend fun searchLists(query: String): List<TraktList> {
        if (query.isBlank() || prefs.traktClientId.isBlank()) return emptyList()
        return Http.get("${api}search/list?query=${query.urlEncode()}&limit=20", headers(withAuth = false)).arr()?.objects().orEmpty()
            .mapNotNull { parseList(it.optJSONObject("list")) }
            .filter { it.count > 0 }
            .sortedByDescending { it.likes }
    }

    /** The movies and shows on a list (episodes/seasons count as their show). */
    override suspend fun listItems(user: String, listId: String): List<Ref> {
        if (prefs.traktClientId.isBlank()) return emptyList()
        if (linked) ensureFresh()
        // Trakt sends long lists a page at a time: keep asking until the last page.
        val all = mutableListOf<JSONObject>()
        var page = 1
        var pages = 1
        do {
            val r = tGet("${api}users/${user.urlEncode()}/lists/${listId.urlEncode()}/items?page=$page&limit=100", headers(), timeoutSec = 30)
            val arr = r.arr() ?: break
            all += arr.objects()
            pages = r.header("x-pagination-page-count")?.toIntOrNull() ?: if (arr.length() >= 100) page + 1 else page
            page++
        } while (page <= pages && page <= 60)
        return all.mapNotNull { o ->
            o.optJSONObject("movie")?.let { m -> tmdbIdOf(m.optJSONObject("ids"))?.let { MediaType.MOVIE to it } }
                ?: o.optJSONObject("show")?.let { sh -> tmdbIdOf(sh.optJSONObject("ids"))?.let { MediaType.TV to it } }
        }.distinct()
    }

    /** TMDb ids of every movie in the user's Trakt watched history. */
    override suspend fun watchedMovieIds(): Set<Int>? {
        if (!linked) return null
        ensureFresh()
        val arr = allPages("sync/watched/movies") ?: return null
        val times = HashMap<Int, Long>()
        arr.objects().forEach { o -> tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))?.let { times[it] = isoToMs(o.optString("last_watched_at")) } }
        movieTimes = times
        return times.keys.toSet()
    }

    /** Paused playback on Trakt: "m:<tmdb>" or "e:<showTmdb>:<s>:<e>" -> percent watched. */
    override suspend fun playbackProgress(): Map<String, Float>? {
        if (!linked) return null
        ensureFresh()
        val arr = allPages("sync/playback", perPage = 200) ?: return null
        val out = HashMap<String, Float>()
        arr.objects().forEach { o ->
            val pct = o.optDouble("progress", 0.0).toFloat()
            when (o.optString("type")) {
                "movie" -> tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))?.let { out["m:$it"] = pct }
                "episode" -> {
                    val show = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids"))
                    val ep = o.optJSONObject("episode")
                    if (show != null && ep != null) out["e:$show:${ep.optInt("season")}:${ep.optInt("number")}"] = pct
                }
            }
        }
        return out
    }

    override val listsWatchedShows: Boolean get() = linked

    /**
     * Every show with watched episodes, as show TMDb id -> "season:episode". Trakt only sends each
     * show's seasons and episodes when asked with extended=progress (without it every show came back
     * empty, so no show got a check mark until its page was opened), and only the first 100 shows
     * unless every page is asked for; extended=progress allows 100 a page. Read in the background.
     */
    override suspend fun watchedShows(): Map<Int, Set<String>>? {
        if (!linked) return null
        ensureFresh()
        val arr = allPages("sync/watched/shows?extended=progress", perPage = 100, uniqueBy = { o -> o.optJSONObject("show")?.optJSONObject("ids")?.opt("trakt") }) ?: return null
        return withContext(Dispatchers.Default) { parseWatchedShows(arr) }.also { lastShows = it }
    }

    @Volatile private var lastShowTimes: Map<Int, Long> = emptyMap()
    override suspend fun lastWatched(): Map<Int, Long> = if (linked) lastShowTimes else emptyMap()

    private fun parseWatchedShows(arr: JSONArray): Map<Int, Set<String>> {
        val out = HashMap<Int, Set<String>>()
        val times = HashMap<Int, Long>()
        var noSeasons = 0
        arr.objects().forEach { o ->
            if (!o.has("seasons")) noSeasons++
            val id = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) ?: return@forEach
            val eps = HashSet<String>()
            o.optJSONArray("seasons")?.objects()?.forEach { season ->
                val sn = season.optInt("number")
                if (sn > 0) season.optJSONArray("episodes")?.objects()?.forEach { ep -> eps += "$sn:${ep.optInt("number")}" }
            }
            if (eps.isNotEmpty()) {
                out[id] = eps
                isoToMs(o.optString("last_watched_at")).takeIf { it > 0 }?.let { times[id] = it }
            }
        }
        lastShowTimes = times
        com.adamsbuilds.valflix.core.AppLog.i("trakt", "watched shows: ${arr.length()} from Trakt, ${out.size} with episodes" +
            if (noSeasons > 0) ", $noSeasons came without their seasons" else "")
        return out
    }

    // ---- Sync watch providers ----

    override val canSync: Boolean get() = linked

    /** Movies, episodes and resume points with when (3 reads, the same lists the check marks use). */
    override suspend fun syncRead(): SyncData? {
        if (!linked) return null
        ensureFresh()
        val mv = allPages("sync/watched/movies") ?: return null
        val sh = allPages("sync/watched/shows?extended=progress", perPage = 100, uniqueBy = { o -> o.optJSONObject("show")?.optJSONObject("ids")?.opt("trakt") }) ?: return null
        val pb = allPages("sync/playback", perPage = 200) ?: return null
        val movies = HashMap<Int, Long>()
        mv.objects().forEach { o -> tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))?.let { movies[it] = isoToMs(o.optString("last_watched_at")) } }
        val episodes = HashMap<Int, Map<String, Long>>()
        var noSeasons = 0
        var noTmdb = 0
        sh.objects().forEach { o ->
            if (!o.has("seasons")) noSeasons++
            val id = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) ?: run { noTmdb++; return@forEach }
            val eps = HashMap<String, Long>()
            o.optJSONArray("seasons")?.objects()?.forEach { season ->
                val sn = season.optInt("number")
                if (sn > 0) season.optJSONArray("episodes")?.objects()?.forEach { ep -> eps["$sn:${ep.optInt("number")}"] = isoToMs(ep.optString("last_watched_at")) }
            }
            if (eps.isNotEmpty()) episodes[id] = eps
        }
        val resume = HashMap<String, Pair<Float, Long>>()
        pb.objects().forEach { o ->
            val pct = o.optDouble("progress", 0.0).toFloat()
            val at = isoToMs(o.optString("paused_at"))
            when (o.optString("type")) {
                "movie" -> tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids"))?.let { resume["m:$it"] = pct to at }
                "episode" -> {
                    val show = tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids"))
                    val ep = o.optJSONObject("episode")
                    if (show != null && ep != null) resume["e:$show:${ep.optInt("season")}:${ep.optInt("number")}"] = pct to at
                }
            }
        }
        AppLog.i("sync", "Trakt read: ${movies.size} movies, ${sh.length()} shows ($noSeasons came without their episodes, $noTmdb without a TMDb id), " +
            "${episodes.values.sumOf { it.size }} episodes, ${resume.size} resume points")
        return SyncData(movies, episodes, resume)
    }

    /** 500 items a request; an unknown time goes in as the release date ("released"), not today. */
    override suspend fun syncAdd(movies: Map<Int, Long>, episodes: Map<Int, Map<String, Long>>, done: (Int) -> Unit): Boolean {
        if (!linked) return false
        ensureFresh()
        var sent = 0
        for ((body, n) in historyBatches(movies, episodes, 500, { o, at -> o.put("watched_at", if (at > 0) msToIso(at) else "released") })) {
            val r = tPost("${api}sync/history", body.toString(), headers())
            if (!r.ok) { com.adamsbuilds.valflix.core.AppLog.w("trakt", "sync: POST sync/history -> HTTP ${r.code} ${r.body.take(160)}"); return false }
            sent += n; done(sent)
        }
        return true
    }

    override fun syncRequests(movies: Int, episodes: Map<Int, Map<String, Long>>): Int = (movies + episodes.values.sumOf { it.size } + 499) / 500

    override suspend fun showWatchedEpisodes(tmdbId: Int, imdbId: String?): Set<String>? {
        if (!linked || imdbId.isNullOrBlank()) return null
        ensureFresh()
        val o = tGet("${api}shows/$imdbId/progress/watched?hidden=false&specials=false", headers()).obj() ?: return null
        val out = HashSet<String>()
        o.optJSONArray("seasons")?.objects()?.forEach { season ->
            val sn = season.optInt("number")
            season.optJSONArray("episodes")?.objects()?.forEach { ep ->
                if (ep.optBoolean("completed")) out += "$sn:${ep.optInt("number")}"
            }
        }
        // That list only counts episodes Trakt says have aired: one out early is left out of it, watched or not.
        val missing = earlyOf(tmdbId).map { (s, e) -> "$s:$e" }.filter { it !in out }.toSet()
        return if (missing.isEmpty()) out else out + watchedEarly(tmdbId, missing)
    }

    /** Which of [episodes] ("season:episode", out early) of a show are in your Trakt history; the last full list's word if it can't be read. */
    private suspend fun watchedEarly(tmdbId: Int, episodes: Set<String>): Set<String> {
        val traktId = showIds[tmdbId] ?: tGet("${api}search/tmdb/$tmdbId?type=show", headers()).arr()?.objects()
            ?.firstNotNullOfOrNull { it.optJSONObject("show")?.optJSONObject("ids")?.optInt("trakt")?.takeIf { id -> id > 0 } }
            ?.also { showIds[tmdbId] = it }
        val history = traktId?.let { tGet("${api}sync/history/shows/$it?page=1&limit=100", headers()).arr() }
        val seen = if (history != null) historyEpisodes(history) else lastShows[tmdbId].orEmpty()
        val found = episodes.filter { it in seen }.toSet()
        com.adamsbuilds.valflix.core.AppLog.i("trakt", "show $tmdbId: out early ${episodes.joinToString()} · watched: ${found.joinToString().ifEmpty { "none" }}" +
            if (history == null) " (history couldn't be read, from the last full list)" else "")
        return found
    }
    private val showIds = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    /** Every show's watched episodes as last read ([watchedShows]). */
    @Volatile private var lastShows: Map<Int, Set<String>> = emptyMap()

    private fun historyBody(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): String {
        val ids = JSONObject().put("tmdb", tmdbId)
        return when {
            type == MediaType.MOVIE -> JSONObject().put("movies", JSONArray().put(JSONObject().put("ids", ids)))
            season == null -> JSONObject().put("shows", JSONArray().put(JSONObject().put("ids", ids)))
            // A whole season.
            episode == null -> JSONObject().put("shows", JSONArray().put(JSONObject().put("ids", ids).put("seasons", JSONArray().put(
                JSONObject().put("number", season)
            ))))
            else -> JSONObject().put("shows", JSONArray().put(JSONObject().put("ids", ids).put("seasons", JSONArray().put(
                JSONObject().put("number", season).put("episodes", JSONArray().put(JSONObject().put("number", episode)))
            ))))
        }.toString()
    }

    /** Marks a movie, an episode, a whole season (no episode), or every aired episode of a show (no season) as watched. */
    override suspend fun markWatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        ensureFresh()
        val r = tPost("${api}sync/history", historyBody(type, tmdbId, season, episode), headers())
        if (!r.ok) com.adamsbuilds.valflix.core.AppLog.w("trakt", "POST sync/history -> HTTP ${r.code} ${r.body.take(160)}")
        if (r.ok && type == MediaType.TV) nextChanged(tmdbId)
        return r.ok
    }

    override suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        ensureFresh()
        val r = tPost("${api}sync/history/remove", historyBody(type, tmdbId, season, episode), headers())
        if (!r.ok) com.adamsbuilds.valflix.core.AppLog.w("trakt", "POST sync/history/remove -> HTTP ${r.code} ${r.body.take(160)}")
        if (r.ok && type == MediaType.TV) nextChanged(tmdbId)
        return r.ok
    }

    // ---- Drop: Trakt drops shows only (users/hidden/dropped); a movie is kept on the device ----

    @Volatile private var droppedCache: Pair<Long, Set<String>>? = null

    override suspend fun droppedKeys(): Set<String>? {
        if (!linked) return null
        droppedCache?.let { (at, keys) -> if (System.currentTimeMillis() - at < 10 * 60_000L) return keys }
        val rows = allPages("users/hidden/dropped?type=show", perPage = 250) ?: return droppedCache?.second
        val keys = rows.objects().mapNotNull { tmdbIdOf(it.optJSONObject("show")?.optJSONObject("ids")) }.map { "t:$it" }.toSet()
        droppedCache = System.currentTimeMillis() to keys
        return keys
    }

    override suspend fun setDropped(type: MediaType, tmdbId: Int, dropped: Boolean): Boolean? {
        if (type != MediaType.TV) return null
        if (!linked) return false
        ensureFresh()
        val body = JSONObject().put("shows", JSONArray().put(JSONObject().put("ids", JSONObject().put("tmdb", tmdbId))))
        val path = "users/hidden/dropped" + if (dropped) "" else "/remove"
        val r = tPost("$api$path", body.toString(), headers())
        if (!r.ok) com.adamsbuilds.valflix.core.AppLog.w("trakt", "POST $path -> HTTP ${r.code} ${r.body.take(160)}")
        droppedCache = null
        nextChanged(tmdbId)
        return r.ok
    }

    /** Removes Trakt's resume points for a movie, an episode, or every episode of a show. */
    override suspend fun clearPlayback(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) {
        if (!linked) return
        ensureFresh()
        val path = if (type == MediaType.MOVIE) "movies" else "episodes"
        allPages("sync/playback/$path", perPage = 200)?.objects().orEmpty().forEach { o ->
            val match = if (type == MediaType.MOVIE) tmdbIdOf(o.optJSONObject("movie")?.optJSONObject("ids")) == tmdbId
            else {
                val ep = o.optJSONObject("episode")
                tmdbIdOf(o.optJSONObject("show")?.optJSONObject("ids")) == tmdbId &&
                    (season == null || (ep?.optInt("season") == season && ep.optInt("number") == episode))
            }
            if (match) o.optLong("id").takeIf { it > 0 }?.let { tDelete("${api}sync/playback/$it", headers()) }
        }
    }

    private fun watchlistBody(type: MediaType, tmdbId: Int): String {
        val key = if (type == MediaType.MOVIE) "movies" else "shows"
        return JSONObject().put(key, JSONArray().put(JSONObject().put("ids", JSONObject().put("tmdb", tmdbId)))).toString()
    }

    override val hasWatchlist = true

    /** Whether a movie or show is on your Trakt watchlist (null = couldn't tell). */
    override suspend fun inWatchlist(type: MediaType, tmdbId: Int): Boolean? {
        if (!linked) return null
        ensureFresh()
        val (path, key) = if (type == MediaType.MOVIE) "movies" to "movie" else "shows" to "show"
        val arr = allPages("sync/watchlist/$path") ?: return null
        return arr.objects().any { tmdbIdOf(it.optJSONObject(key)?.optJSONObject("ids")) == tmdbId }
    }

    override suspend fun addToWatchlist(type: MediaType, tmdbId: Int): Boolean {
        ensureFresh()
        return tPost("${api}sync/watchlist", watchlistBody(type, tmdbId), headers()).ok
    }

    override suspend fun removeFromWatchlist(type: MediaType, tmdbId: Int): Boolean {
        ensureFresh()
        return tPost("${api}sync/watchlist/remove", watchlistBody(type, tmdbId), headers()).ok
    }

    override suspend fun rate(type: MediaType, tmdbId: Int, rating: Int?): Boolean {
        ensureFresh()
        return tPost("${api}sync/ratings" + if (rating == null) "/remove" else "", ratingBody(type, tmdbId, rating).toString(), headers()).ok
    }

    override suspend fun scrobble(event: WatchEvent): Boolean {
        if (!linked) return false
        ensureFresh()
        if (event.type == MediaType.TV && event.progressPct >= 80.0) nextChanged(event.tmdbId)
        val body = JSONObject().put("progress", event.progressPct.coerceIn(0.0, 100.0))
        if (event.type == MediaType.MOVIE) {
            body.put("movie", JSONObject().put("ids", JSONObject().put("tmdb", event.tmdbId)))
        } else {
            body.put("show", JSONObject().put("ids", JSONObject().put("tmdb", event.tmdbId)))
            body.put("episode", JSONObject().put("season", event.season).put("number", event.episode))
        }
        val r = tPost("${api}scrobble/stop", body.toString(), headers())
        if (r.ok) return true
        AppLog.w("trakt", "POST scrobble/stop -> HTTP ${r.code} ${r.body.take(160)}")
        // Trakt has no title with that TMDb number: asked again by its IMDb number.
        if (r.code != 404) return false
        val imdb = runCatching { imdbOf?.invoke(event.type, event.tmdbId) }.getOrNull()?.takeIf { it.startsWith("tt") } ?: return false
        body.getJSONObject(if (event.type == MediaType.MOVIE) "movie" else "show").put("ids", JSONObject().put("imdb", imdb))
        val again = tPost("${api}scrobble/stop", body.toString(), headers())
        AppLog.i("trakt", "asked by IMDb number ($imdb) instead -> " + if (again.ok) "found" else "HTTP ${again.code} ${again.body.take(100)}")
        if (again.ok) ImdbOnly.add(prefs, imdb, event.tmdbId)
        return again.ok
    }
}
