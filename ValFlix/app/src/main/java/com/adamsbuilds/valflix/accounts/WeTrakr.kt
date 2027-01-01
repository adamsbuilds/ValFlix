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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/**
 * WeTrakr (wetrakr.com), signed in with a device code (a code on the TV, approved on the phone; the QR
 * code opens the approval page). History, resume points, Continue Watching, Next Episode, the
 * Watchlist ("Planning"), ratings and lists, all by TMDb id. (WeTrakr's recommendations aren't part of its
 * public API: they answer 403 NOT_PUBLIC, so ValFlix doesn't offer a WeTrakr Recommended row.)
 *
 * Built to WeTrakr's API docs (https://api.wetrakr.com/#/sync, changelog 1.0.7):
 * - Every request carries wetrakr-api-version: 1 and the app's client id (wetrakr-api-key). ValFlix is an
 *   app people install, so it never sends a client secret (WeTrakr's docs: only from a server).
 * - Access tokens last 7 days, refresh tokens 180 and rotate on every use; the old one stops working a
 *   minute later, so renewals go through [SignIn] (sent once, saved at once, resent only inside 45 s).
 * - Limits are per user once signed in (free: 200 reads and 60 writes a minute; VIP many more). ValFlix's
 *   key is a production key, so a VIP member gets VIP limits: [RateGuard] reads WeTrakr's RateLimit
 *   headers and paces to whatever that account is allowed.
 * - Each account has a daily allowance per app. The library is kept on the device and kept current from
 *   WeTrakr's journal (see [Store]): one request says whether anything changed, one more says what. Big lists are read as compact pages (5,000 a page, by cursor).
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

    override val linked: Boolean get() = prefs.str("wetrakr.token").isNotBlank()
    override fun unlink() {
        prefs.remove("wetrakr.token", "wetrakr.refresh", "wetrakr.expires", "wetrakr.user", "wetrakr.status", "wetrakr.status_at")
        signIn.forget()
        store = null; storeLoaded = true; sectionsHeld = null; sectionsAt = 0L
        playingHeld = null; playingFor = -1
        runCatching { storeFile.delete() }
        lists = null; listItemsHeld.clear()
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
        // No retry on "too many requests" here: each one counts against the account's daily allowance too.
        signIn.call { Http.get(base + path, headers(), timeoutSec = 30) }.also { log("GET ${path.substringBefore('?')}", it) }

    private suspend fun send(method: String, path: String, body: JSONObject): HttpResult {
        // One key per write, kept across the renewal retry inside [SignIn.call].
        val h = headers(idempotent = true)
        return signIn.call {
            Http.postJson(base + path, body.toString(), h + (headers().filterKeys { it == "Authorization" }), method = method)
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
    /**
     * Name and plan: read once when linked, then kept a day (they hardly ever change, and each read is two
     * requests). Settings shows the kept line until then.
     */
    override suspend fun status(): String? = try {
        // A kept line without the username ("Linked · Free", from before the name was found) is read again.
        val held = prefs.str("wetrakr.status").takeIf { it.isNotBlank() && !it.startsWith("Linked") && System.currentTimeMillis() - prefs.long("wetrakr.status_at") < 24 * 3_600_000L }
        held ?: readStatus()?.also { if (it != "Linked") prefs.setNow(mapOf("wetrakr.status" to it, "wetrakr.status_at" to System.currentTimeMillis())) }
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
        // WeTrakr keeps the name under info (info.username, info.display_name).
        val holders = listOfNotNull(acct.optJSONObject("info"), acct.optJSONObject("user"), acct.optJSONObject("account"), acct.optJSONObject("profile"), acct.optJSONObject("data"), acct)
        val who = holders.firstNotNullOfOrNull { h -> h.str("username") ?: h.str("user_name") ?: h.str("slug") ?: h.str("display_name") ?: h.str("name") }
            ?: prefs.str("wetrakr.user").ifBlank { null }
            ?: run { AppLog.w("wetrakr", "account: no username in the answer (HTTP ${r.code})"); "Linked" }
        if (who != "Linked" && prefs.str("wetrakr.user") != who) prefs.set("wetrakr.user", who)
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
        (o.optJSONArray("items") ?: o.optJSONArray("data") ?: o.optJSONArray("results") ?: o.optJSONArray("entries")
            ?: o.optJSONArray("journal") ?: o.optJSONArray("changes") ?: o.optJSONArray("rows") ?: o.optJSONArray("lists"))?.objects()
            // Any other wrapper: its one array of objects.
            ?: o.keys().asSequence().mapNotNull { k -> o.optJSONArray(k)?.takeIf { a -> a.length() == 0 || a.optJSONObject(0) != null } }
                .singleOrNull()?.objects()
    }

    /** The shape of an answer (field names only, nothing of their values), for the log. */
    private fun shapeOf(r: HttpResult): String = r.obj()?.let { o ->
        "object{" + o.keys().asSequence().joinToString(",") { k -> k + when (o.opt(k)) { is JSONArray -> "[]"; is JSONObject -> "{}"; else -> "" } } + "}"
    } ?: r.arr()?.let { a -> "array of ${a.length()}" + (a.optJSONObject(0)?.let { f -> " {" + f.keys().asSequence().joinToString(",") + "}" } ?: "") }
        ?: "not JSON (${r.body.length} chars)"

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
            val rows = rowsOf(r) ?: return null
            out += rows
            // WeTrakr sends a next cursor even on the last page: following it read up to 40 empty pages of
            // every list, every time (thousands of requests a day). A page that isn't full is the last one.
            val next = r.header("x-pagination-next")?.takeIf { it.isNotBlank() && it != after }
            after = if (rows.size < 5000) null else next
        } while (after != null && ++pages < 40)
        return out
    }

    /** Every row of a paged list (100 a page), up to [maxPages]. Null when the first page failed. */
    private suspend fun paged(path: String, maxPages: Int = 20, fetch: (suspend (String) -> HttpResult)? = null): List<JSONObject>? {
        val out = mutableListOf<JSONObject>()
        var page = 1
        while (page <= maxPages) {
            val sep = if ('?' in path) "&" else "?"
            val r = fetch?.invoke("$path${sep}limit=100&page=$page") ?: get("$path${sep}limit=100&page=$page")
            if (!r.ok) return if (page == 1) null else out
            val rows = rowsOf(r) ?: return if (page == 1) null else out
            out += rows
            val count = r.header("x-pagination-page-count")?.toIntOrNull() ?: 1
            if (rows.isEmpty() || page >= count) break
            page++
        }
        return out
    }

    // ---- Your library, kept on the device and brought up to date from WeTrakr's journal ----

    /**
     * Everything ValFlix shows from WeTrakr: watched movies and episodes, the Planning list (the Watchlist),
     * the shows you're watching, and where the journal was last read. Kept on the device (wetrakr_store.json).
     *
     * How it stays current, the way WeTrakr's docs ask (each request counts against the account's daily
     * allowance, so nothing is read again that doesn't need to be):
     * 1. Last activities (one request, at most every 5 minutes) says whether anything moved.
     * 2. If it did, the journal (one request) says which titles changed and how, and only those are applied.
     * 3. A whole list is read again only the first time, when the journal has expired (30 days), or for a
     *    change the journal can't spell out (a play taken away: other plays of it may remain).
     * ValFlix's own marks are applied to the kept copy straight away, so they need no reading at all.
     */
    private class Store(
        val movies: HashMap<Int, Long> = HashMap(),
        val episodes: HashMap<Int, HashMap<String, Long>> = HashMap(),
        /** "m:<tmdb>" or "t:<tmdb>" -> the Watchlist entry, in WeTrakr's order. */
        val planning: LinkedHashMap<String, RowEntry> = LinkedHashMap(),
        val watching: LinkedHashSet<Int> = LinkedHashSet(),
        /** Shows put on pause at WeTrakr: a new episode doesn't bring them back. Null: not read yet. */
        var paused: Set<Int>? = null,
        /** The journal is read from here (ISO time of the last entry applied). */
        var mark: String = "",
        /** Last activities as last applied (only the parts that matter here). */
        var stamp: String? = null,
        /** Bumps on every change, so screens know to redraw. */
        var version: Int = 0,
    )

    private val storeLock = kotlinx.coroutines.sync.Mutex()
    @Volatile private var store: Store? = null
    @Volatile private var storeLoaded = false
    /** When ValFlix last changed something itself: the journal shows it a few seconds later, so it isn't read before then. */
    @Volatile private var ownWriteAt = 0L

    private val storeFile get() = java.io.File(prefs.filesDir, "wetrakr_store.json")

    private fun saveStore(st: Store) = runCatching {
        val o = JSONObject().put("mark", st.mark).put("stamp", st.stamp ?: "").put("version", st.version)
        o.put("movies", JSONObject().apply { st.movies.forEach { (k, v) -> put(k.toString(), v) } })
        o.put("episodes", JSONObject().apply { st.episodes.forEach { (show, eps) -> put(show.toString(), JSONObject().apply { eps.forEach { (k, v) -> put(k, v) } }) } })
        o.put("planning", JSONArray().apply { st.planning.values.forEach { e -> put(JSONArray().put(if (e.type == MediaType.MOVIE) "m" else "t").put(e.tmdbId).put(e.at)) } })
        o.put("watching", JSONArray().apply { st.watching.forEach { put(it) } })
        st.paused?.let { p -> o.put("paused", JSONArray().apply { p.forEach { put(it) } }) }
        storeFile.writeText(o.toString())
    }

    private fun loadStore(): Store? = runCatching {
        if (!storeFile.exists()) return null
        val o = JSONObject(storeFile.readText())
        val st = Store(mark = o.optString("mark"), stamp = o.optString("stamp").ifBlank { null }, version = o.optInt("version"))
        o.optJSONObject("movies")?.let { m -> m.keys().forEach { k -> k.toIntOrNull()?.let { st.movies[it] = m.optLong(k) } } }
        o.optJSONObject("episodes")?.let { e -> e.keys().forEach { k ->
            val eps = e.optJSONObject(k) ?: return@forEach
            k.toIntOrNull()?.let { show -> st.episodes[show] = HashMap(eps.keys().asSequence().associateWith { eps.optLong(it) }) }
        } }
        o.optJSONArray("planning")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONArray(it) }.forEach { p ->
            val t = if (p.optString(0) == "m") MediaType.MOVIE else MediaType.TV
            st.planning["${p.optString(0)}:${p.optInt(1)}"] = RowEntry(t, p.optInt(1), at = p.optLong(2))
        } }
        o.optJSONArray("watching")?.let { a -> (0 until a.length()).forEach { st.watching += a.optInt(it) } }
        o.optJSONArray("paused")?.let { a -> st.paused = (0 until a.length()).map { a.optInt(it) }.toSet() }
        if (st.mark.isBlank()) null else st
    }.getOrNull()

    /** Last activities, kept 5 minutes; only the parts the library follows make up its stamp. */
    @Volatile private var sectionsAt = 0L
    @Volatile private var sectionsHeld: String? = null

    @Volatile private var poolSlow = false
    /** last_playback_at as last seen, and as last taken in (null: WeTrakr didn't send it). */
    @Volatile private var playbackNow: String? = null
    @Volatile private var playbackKnown: String? = null
    /** When ValFlix itself last told WeTrakr about playback (its own moves of last_playback_at). */
    @Volatile private var ownPlaybackAt = 0L
    /** The last check saw a change the journal doesn't show yet. */
    @Volatile private var journalBehind = false

    private fun isoMs(s: String?): Long? = s?.let {
        runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull()
            ?: runCatching { java.time.OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull()
    }

    /** The newest time anywhere in a last-activities section. */
    private fun newestIn(v: Any?): Long = when (v) {
        is JSONObject -> v.keys().asSequence().maxOfOrNull { newestIn(v.opt(it)) } ?: 0L
        is JSONArray -> (0 until v.length()).maxOfOrNull { newestIn(v.opt(it)) } ?: 0L
        is String -> isoMs(v) ?: 0L
        else -> 0L
    }

    private suspend fun activitiesStamp(): String? {
        val now = System.currentTimeMillis()
        // ValFlix's shared WeTrakr allowance nearly gone (under 10%): checked every 20 minutes instead of 5
        // until it resets, so it lasts for everyone.
        val low = RateGuard.wetrakrPoolLow()
        if (low != poolSlow) {
            poolSlow = low
            AppLog.i("wetrakr", if (low) "shared allowance under 10%: checking for changes every 20 minutes" else "shared allowance fine: checking for changes every 5 minutes")
        }
        sectionsHeld?.takeIf { now - sectionsAt < (if (low) 20 else 5) * 60_000L }?.let { return it }
        // No answer a moment ago (paused, offline): not asked again for 30 seconds.
        if (sectionsHeld == null && sectionsAt != 0L && now - sectionsAt < 30_000L) return null
        val o = if (!linked) null else get("sync/last_activities").takeIf { it.ok }?.obj()
        o?.let { a -> sample("last activities keys") { a.keys().asSequence().joinToString() } }
        // The fields inside the title sections (names only): which of them playback elsewhere moves.
        o?.let { a -> sample("last activities fields") {
            listOf("movies", "shows", "episodes").joinToString(" · ") { sec ->
                "$sec{" + (a.optJSONObject(sec)?.keys()?.asSequence()?.joinToString(",") ?: "") + "}"
            }
        } }
        // A change newer than journal_visible_until isn't in the journal yet (it shows about 5 s later).
        // Playback (last_playback_at) is followed on its own: it isn't in the journal, and it only means the
        // resume points moved. The rest of each section is what the journal is read for.
        fun tracking(sec: String): Any? = o?.optJSONObject(sec)?.let { j -> JSONObject(j.toString()).apply { remove("last_playback_at") } } ?: o?.opt(sec)
        journalBehind = o?.let { a ->
            val visible = isoMs(a.str("journal_visible_until")) ?: return@let false
            val newest = listOf("movies", "shows", "episodes").maxOfOrNull { newestIn(tracking(it)) } ?: 0L
            newest > visible
        } ?: false
        playbackNow = o?.let { a -> listOf("movies", "episodes").mapNotNull { a.optJSONObject(it)?.str("last_playback_at") }.takeIf { it.isNotEmpty() }?.joinToString("|") }
        sectionsAt = now
        sectionsHeld = o?.let { listOf("movies", "shows", "episodes").joinToString("|") { tracking(it)?.toString().orEmpty() }.hashCode().toString() }
        return sectionsHeld
    }

    private fun isoNow(minusMs: Long = 0) = java.time.Instant.ofEpochMilli(System.currentTimeMillis() - minusMs).toString()

    /** A copy to read from (the kept one changes under a reader as the journal is applied). */
    private fun Store.snapshot() = Store(
        HashMap(movies), HashMap(episodes.mapValues { HashMap(it.value) }), LinkedHashMap(planning), LinkedHashSet(watching), paused, mark, stamp, version,
    )

    /** The library as it is now (read in full only the first time), or null when WeTrakr can't be reached and nothing is kept. */
    private suspend fun synced(): Store? = syncedLive()?.let { storeLock.withLock { it.snapshot() } }

    private suspend fun syncedLive(): Store? = storeLock.withLock {
        if (!linked) return@withLock null
        if (!storeLoaded) { storeLoaded = true; store = loadStore() }
        // Nothing kept yet and the first full read failed a moment ago: not tried again on every screen.
        val held = store ?: run {
            if (System.currentTimeMillis() - fullFailedAt < 60_000L) return@withLock null
            full(null).also { if (it == null) fullFailedAt = System.currentTimeMillis() }
        } ?: return@withLock null
        // ValFlix's own change was applied already; the journal shows it a few seconds later.
        if (System.currentTimeMillis() - ownWriteAt < 8_000L) return@withLock held
        val stamp = activitiesStamp() ?: return@withLock held
        // Playback moved: the resume points are read again, unless it was ValFlix's own (already set here).
        playbackNow?.let { pb ->
            if (pb != playbackKnown) {
                // Ours when the newest playback time is no later than ValFlix's own last one (2 minutes' leeway
                // for the clocks); a check can come minutes after it, so the time itself is compared.
                val newest = pb.split("|").mapNotNull { isoMs(it) }.maxOrNull()
                val outside = playbackKnown != null && (newest == null || newest - ownPlaybackAt > 2 * 60_000L)
                playbackKnown = pb
                if (outside) {
                    playingStale = true
                    held.version++
                    AppLog.i("wetrakr", "playback changed elsewhere: reading resume points again")
                }
            }
        }
        if (stamp == held.stamp) return@withLock held
        // One try per change: if it didn't work out, not again on every screen (only when something
        // else changes, or after 5 minutes).
        journalTried?.let { (s, at) -> if (s == stamp && System.currentTimeMillis() - at < 5 * 60_000L) return@withLock held }
        journalTried = stamp to System.currentTimeMillis()
        val behind = journalBehind
        when (applyJournal(held)) {
            true -> {
                if (journalApplied > 0) held.version++
                // Not in the journal yet: what's there is kept, the rest is read on a check in about 10 s.
                if (behind) { sectionsAt = System.currentTimeMillis() - 5 * 60_000L + 10_000L; AppLog.i("wetrakr", "journal: a change isn't in it yet, looking again shortly") }
                else held.stamp = stamp
                // Playback on another device isn't in the journal: resume points are read again (soon), unless
                // this was just ValFlix's own change coming back.
                // (Without last_playback_at to go by: any outside change may have been playback too.)
                if (playbackNow == null && System.currentTimeMillis() - ownWriteAt > 30_000L) playingStale = true
                // (A failed or early try waits: the next one comes after the 10 s, not on every screen meanwhile.)
                journalTried = if (behind) stamp to (System.currentTimeMillis() - 5 * 60_000L + 10_000L) else null
                saveStore(held); held
            }
            false -> full(held)?.also { journalTried = null; playingStale = true } ?: held
            null -> held
        }
    }

    @Volatile private var fullFailedAt = 0L
    @Volatile private var journalApplied = 0
    /** The last change the journal was asked about, and when (so a failed try isn't repeated at once). */
    @Volatile private var journalTried: Pair<String, Long>? = null

    /** Reads the whole library (first link, or the journal can't help): six requests. */
    private suspend fun full(previous: Store?): Store? = coroutineScope {
        val mark = isoNow(10 * 60_000L)
        val stamp = activitiesStamp()
        val m = async { compact("sync/tracking/watched/movies") }
        val e = async { compact("sync/tracking/watched/episodes") }
        val pm = async { compact("sync/tracking/planning/movies") }
        val ps = async { compact("sync/tracking/planning/shows") }
        val w = async { paged("sync/tracking/watching/shows?sort_by=my_last_watched&sort_dir=desc", maxPages = 3) }
        val st = Store(mark = mark, stamp = stamp, version = (previous?.version ?: 0) + 1)
        val movieRows = m.await() ?: return@coroutineScope null
        val episodeRows = e.await() ?: return@coroutineScope null
        val planMovies = pm.await() ?: return@coroutineScope null
        val planShows = ps.await() ?: return@coroutineScope null
        movieRows.firstOrNull()?.let { r -> sample("watched movie row") { r.toString() } }
        fillMovies(st, movieRows)
        fillEpisodes(st, episodeRows)
        planMovies.forEach { r -> tmdbIdOf(r.optJSONObject("ids"))?.let { st.planning["m:$it"] = RowEntry(MediaType.MOVIE, it, at = at(r)) } }
        planShows.forEach { r -> tmdbIdOf(r.optJSONObject("ids"))?.let { st.planning["t:$it"] = RowEntry(MediaType.TV, it, at = at(r)) } }
        w.await()?.mapNotNull { tmdbOf(it) }?.forEach { st.watching += it }
        AppLog.i("wetrakr", "library read in full: ${st.movies.size} movies, ${st.episodes.values.sumOf { it.size }} episodes of " +
            "${st.episodes.size} shows, ${st.planning.size} on the watchlist, watching ${st.watching.size} shows")
        store = st
        saveStore(st)
        st
    }

    private fun fillMovies(st: Store, rows: List<JSONObject>) =
        rows.forEach { r -> tmdbIdOf(r.optJSONObject("ids"))?.let { st.movies[it] = maxOf(st.movies[it] ?: 0L, at(r)) } }

    private fun fillEpisodes(st: Store, rows: List<JSONObject>) = rows.forEach { r ->
        val show = tmdbIdOf(r.optJSONObject("show_ids")) ?: tmdbIdOf(r.optJSONObject("show")?.optJSONObject("ids")) ?: return@forEach
        val (s, n) = sxe(r) ?: return@forEach
        val eps = st.episodes.getOrPut(show) { HashMap() }
        eps["$s:$n"] = maxOf(eps["$s:$n"] ?: 0L, at(r))
    }

    /**
     * Watched lists to read again in full after the journal: a play taken away (only the whole list shows
     * what's left). Just that list, not the library.
     */
    private val readAgain = HashSet<String>()
    /**
     * Episodes the journal names without their show and number (it gives only the episode's own ids):
     * the watched episodes that changed since the last mark are read instead (one small request, each row
     * with its show's TMDb id, season and number).
     */
    @Volatile private var readSince = false

    /** Plays ValFlix made itself and already applied here (from WeTrakr's answers): skipped in the journal. */
    private val ownPlays = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    private fun notePlays(r: HttpResult) {
        fun walk(v: Any?) {
            when (v) {
                is JSONObject -> v.keys().forEach { k -> if (k == "play_id") v.str(k)?.let { ownPlays += it } else walk(v.opt(k)) }
                is JSONArray -> for (i in 0 until v.length()) walk(v.opt(i))
            }
        }
        walk(r.obj() ?: r.arr())
        synchronized(ownPlays) { while (ownPlays.size > 500) ownPlays.remove(ownPlays.first()) }
    }

    /**
     * Applies what changed since the last mark. True: done. False: the journal can't be used (expired, or a
     * change it can't spell out), so the library is read in full. Null: no answer, try again later.
     */
    private suspend fun applyJournal(st: Store): Boolean? {
        var page = 1
        var newest = st.mark
        var applied = 0
        var needFull = false
        readAgain.clear()
        readSince = false
        var skipped = 0
        while (page <= 10) {
            val r = get("sync/journal?from_date=${st.mark.urlEncode()}&category=watched,watching,waiting,planning,dropped,paused&limit=1000&page=$page")
            if (r.code == 400 && r.body.contains("JOURNAL_EXPIRED")) { AppLog.i("wetrakr", "journal expired: reading the library in full"); return false }
            if (!r.ok) return null
            sample("journal answer") { shapeOf(r) }
            val rows = rowsOf(r) ?: run {
                AppLog.w("wetrakr", "journal: couldn't read the answer (${shapeOf(r)}): reading the library in full instead")
                return false
            }
            rows.firstOrNull()?.let { e -> sample("journal entry") { e.keys().asSequence().joinToString() } }
            // Which kinds of change WeTrakr writes (category / status / type, no titles), to map them exactly.
            if (rows.isNotEmpty()) sample("journal values") {
                rows.map { "${it.str("category")}/${it.str("action") ?: it.str("status")}/${it.str("type")}" }.distinct().take(12).joinToString()
            }
            for (e in rows) {
                // ValFlix's own play, already applied when it was made.
                if (e.str("play_id")?.let { it in ownPlays } == true) { skipped++; e.str("action_at")?.let { newest = it }; continue }
                if (!applyEntry(st, e)) needFull = true
                e.str("action_at")?.let { newest = it }
                applied++
            }
            val count = r.header("x-pagination-page-count")?.toIntOrNull() ?: 1
            if (rows.isEmpty() || page >= count) break
            page++
        }
        if (needFull) { AppLog.i("wetrakr", "journal: $applied changes, one it can't spell out: reading the library in full"); return false }
        if (skipped > 0) AppLog.i("wetrakr", "journal: $skipped of ValFlix's own plays skipped (already applied)")
        if (readSince && "episodes" !in readAgain) {
            // A few minutes back from the last mark, so nothing near it slips through.
            val since = isoMs(st.mark)?.let { java.time.Instant.ofEpochMilli(it - 5 * 60_000L).toString() } ?: st.mark
            val rows = compact("sync/tracking/watched/episodes?from_date=${since.urlEncode()}") ?: return null
            fillEpisodes(st, rows)
            AppLog.i("wetrakr", "journal: read ${rows.size} changed watched episodes (it didn't say which show)")
            if (applied == 0) applied = 1
        }
        if (readAgain.isNotEmpty()) {
            if ("movies" in readAgain) {
                val rows = compact("sync/tracking/watched/movies") ?: return null
                st.movies.clear(); fillMovies(st, rows)
            }
            if ("episodes" in readAgain) {
                val rows = compact("sync/tracking/watched/episodes") ?: return null
                st.episodes.clear(); fillEpisodes(st, rows)
            }
            AppLog.i("wetrakr", "journal: read your watched ${readAgain.sorted().joinToString(" and ")} again (a change it can't place)")
            if (applied == 0) applied = 1
        }
        st.mark = newest
        if (applied > 0) AppLog.i("wetrakr", "journal: $applied changes applied")
        journalApplied = applied
        return true
    }

    /** One journal entry. False when it can't be applied exactly (then the library is read in full). */
    /** What an entry did: added (true), removed (false), or can't tell (null). WeTrakr names it "status". */
    private fun addedOf(e: JSONObject, category: String): Boolean? {
        val raw = (e.str("action") ?: e.str("status") ?: e.str("event") ?: e.str("change")).orEmpty().lowercase()
        return when {
            raw.isEmpty() -> null
            "remov" in raw || "delet" in raw || raw == "left" || raw == "unwatched" -> false
            "add" in raw || "updat" in raw || "creat" in raw || raw == "entered" || raw == category -> true
            else -> null
        }
    }

    private fun applyEntry(st: Store, e: JSONObject): Boolean {
        val category = e.str("category").orEmpty().lowercase()
        val added = addedOf(e, category) ?: run {
            AppLog.i("wetrakr", "journal: can't tell what \"$category / ${(e.str("action") ?: e.str("status") ?: e.str("event")).orEmpty()}\" did")
            return false
        }
        val type = typeOf(e)
        val at = timeOf(e, "watched_at", "tracked_at", "action_at").takeIf { it > 0 } ?: System.currentTimeMillis()
        val id = tmdbOf(e)
        when (category) {
            "watched" -> when (type) {
                "movie" -> {
                    if (id == null) return false
                    // A play taken away: whether others are left only the list says.
                    if (!added) { readAgain += "movies" } else { st.movies[id] = maxOf(st.movies[id] ?: 0L, at) }
                }
                "episode" -> {
                    val place = sxe(e)
                    if (!added) readAgain += "episodes"
                    else if (id == null || place == null) readSince = true
                    else {
                        val eps = st.episodes.getOrPut(id) { HashMap() }
                        eps["${place.first}:${place.second}"] = maxOf(eps["${place.first}:${place.second}"] ?: 0L, at)
                    }
                }
                // A show or season entering or leaving watched: its episodes come as their own plays.
                else -> Unit
            }
            "planning" -> {
                val kind = kindOf(e) ?: return type != "movie" && type != "show"
                if (id == null) return false
                val key = (if (kind == MediaType.MOVIE) "m:" else "t:") + id
                if (added) st.planning[key] = RowEntry(kind, id, at = at) else st.planning.remove(key)
            }
            "watching" -> if (type == "show") {
                if (id == null) return false
                if (added) { st.watching += id; st.paused = st.paused?.minus(id) } else st.watching -= id
            }
            // Caught up, dropped or paused: no longer "watching".
            "waiting", "dropped", "paused" -> if (type == "show" && id != null) {
                if (added) st.watching -= id
                st.paused = st.paused?.let { if (category == "paused" && added) it + id else it - id }
            }
        }
        return true
    }

    /** A change ValFlix made itself, applied to the kept copy at once. */
    private suspend fun local(change: (Store) -> Unit) = storeLock.withLock {
        val st = store ?: return@withLock
        change(st)
        st.version++
        ownWriteAt = System.currentTimeMillis()
        saveStore(st)
    }

    /** A change whose result ValFlix can't work out itself (a whole season or show): the journal is read soon. */
    private suspend fun readSoon() = storeLock.withLock {
        ownWriteAt = System.currentTimeMillis()
        sectionsAt = 0L
        store?.stamp = null
    }

    override fun freshen() { sectionsAt = 0L }

    /** With the day: episodes come out overnight with nothing changed at WeTrakr, and the rows are due a look. */
    override suspend fun activityStamp(): String? = if (linked) synced()?.let { "wetrakr:${it.version}:${java.time.LocalDate.now()}" } else null

    override suspend fun watchedMovieIds(): Set<Int>? = synced()?.movies?.keys?.toSet()

    override val listsWatchedShows: Boolean get() = linked

    override suspend fun watchedShows(): Map<Int, Set<String>>? =
        synced()?.episodes?.mapValues { (_, eps) -> eps.keys.filter { !it.startsWith("0:") }.toSet() }?.filterValues { it.isNotEmpty() }

    override suspend fun lastWatched(): Map<Int, Long> =
        synced()?.episodes?.mapValues { (_, eps) -> eps.values.maxOrNull() ?: 0L }?.filterValues { it > 0 }.orEmpty()

    override suspend fun showWatchedEpisodes(tmdbId: Int, imdbId: String?): Set<String>? =
        synced()?.episodes?.get(tmdbId)?.keys?.toSet() ?: if (linked) emptySet() else null

    // ---- Resume points ("playing": paused part-way, from scrobbles) ----

    /**
     * Read again (two requests) only when something changed on WeTrakr that wasn't ValFlix's own doing
     * (another device may have played something), at most once a minute. ValFlix's own marks and stops
     * update them here. [playingFor] -1: read on the next look.
     */
    @Volatile private var playingHeld: List<JSONObject>? = null
    @Volatile private var playingFor = -1
    @Volatile private var playingStale = false
    @Volatile private var playingReadAt = 0L

    private suspend fun playingRows(): List<JSONObject> {
        synced() ?: return emptyList()
        // Rows asking at the same moment share one read.
        return playingLock.withLock { playingRowsLocked() }
    }

    private val playingLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun playingRowsLocked(): List<JSONObject> {
        val due = playingStale
        playingHeld?.takeIf { playingFor != -1 && !due }?.let { return it }
        val rows = coroutineScope {
            val m = async { paged("sync/tracking/playing/movies", maxPages = 2) }
            val e = async { paged("sync/tracking/playing/episodes", maxPages = 2) }
            val mv = m.await(); val ep = e.await()
            if (mv == null || ep == null) null else mv + ep
        } ?: return playingHeld.orEmpty()
        rows.firstOrNull()?.let { r -> sample("playing row") { r.toString() } }
        playingHeld = rows
        playingFor = 0; playingStale = false; playingReadAt = System.currentTimeMillis()
        return rows
    }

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

    /**
     * The next episode of each show you're watching: the next aired one after the furthest you've seen
     * (worked out like everywhere else in ValFlix). Which shows: WeTrakr's "watching" list, and any other show
     * you've seen some of with an episode out since you last watched it. Those matter because WeTrakr takes a
     * show off "watching" once you're caught up ("waiting": caught up, still airing; "watched" if it has ended),
     * and its docs name no move back when an episode airs, only when you watch one. Paused and dropped shows are left alone.
     */
    private suspend fun nextEpisodes(): List<RowEntry> = coroutineScope {
        val st = synced() ?: return@coroutineScope emptyList()
        val eps = st.episodes.mapValues { HashMap(it.value) }
        fun lastOf(show: Int) = eps[show]?.values?.maxOrNull() ?: 0L
        val watchingNow = st.watching.toSet()
        val paused = pausedShows(st)
        val resting = paused + droppedKeys().orEmpty().mapNotNull { it.removePrefix("t:").toIntOrNull() }
        val rest = eps.keys.filter { it !in watchingNow && it !in resting }.sortedByDescending { lastOf(it) }
        val gate = kotlinx.coroutines.sync.Semaphore(6)
        // The most recent ones now; the long tail of a big history without holding the row up.
        val back = rest.take(60).map { show -> async { if (outSince(newestOutOf(show, gate), lastOf(show))) show else null } }.mapNotNull { it.await() }
        val tail = rest.drop(60)
        val backOlder = tail.filter { show -> newestOut[show]?.let { (_, day) -> outSince(day, lastOf(show)) } == true }
        checkOlder(tail.filter { (newestOut[it]?.first ?: 0L) < System.currentTimeMillis() }.associateWith { lastOf(it) })
        val out = (watchingNow.sortedByDescending { lastOf(it) } + back + backOlder).map { show ->
            async {
                val seen = eps[show].orEmpty()
                val furthest = seen.keys.mapNotNull { k -> k.split(":").let { p -> p.getOrNull(0)?.toIntOrNull()?.let { s -> p.getOrNull(1)?.toIntOrNull()?.let { e -> s to e } } } }
                    .filter { it.first > 0 }.maxWithOrNull(compareBy<Pair<Int, Int>>({ it.first }, { it.second })) ?: return@async null
                // Nothing watched in it since it was worked out, and the same day: still so (TMDb's answers are kept an hour too).
                val sig = "${seen.size}|${lastOf(show)}|${java.time.LocalDate.now()}"
                nextHeld[show]?.let { (was, at, e) -> if (was == sig && System.currentTimeMillis() - at < 3_600_000L) return@async e }
                gate.withPermit {
                    val d = runCatching { tmdb.details(MediaType.TV, show) }.getOrNull() ?: return@withPermit null
                    var unread = false
                    val found = runCatching { NextUp.nextAired(d, { n -> tmdb.season(show, n).also { if (it.isEmpty()) unread = true } }, furthest.first, furthest.second) }
                    if (found.isFailure) return@withPermit null
                    val entry = found.getOrNull()?.takeIf { "${it.season}:${it.number}" !in seen }
                        ?.let { RowEntry(MediaType.TV, show, it.season, it.number, null, lastOf(show)) }
                    // A season that came back empty may be TMDb not answering, not you being caught up: asked again next time.
                    if (entry != null || !unread) nextHeld[show] = Triple(sig, System.currentTimeMillis(), entry)
                    entry
                }
            }
        }.mapNotNull { it.await() }
        val others = (back + backOlder).toSet()
        val came = out.filter { it.tmdbId in others }
        val line = "next episodes: ${out.size} · ${watchingNow.size} watching, ${others.size} of ${rest.size} others with an episode out since, " +
            "${paused.size} paused, ${(resting - paused).size} dropped" +
            if (came.isEmpty()) "" else " · brought back: " + came.take(12).joinToString { "${it.tmdbId} S${it.season}E${it.episode}" }
        if (line != loggedNext) { loggedNext = line; AppLog.i("wetrakr", line) }
        out
    }

    @Volatile private var loggedNext = ""
    @Volatile private var pausedTriedAt = 0L
    /** Each show's next episode as last worked out: what you'd watched and the day, when, and the episode (null: none). */
    private val nextHeld = java.util.concurrent.ConcurrentHashMap<Int, Triple<String, Long, RowEntry?>>()

    /** Your paused shows ("on hold", a list only you change): read once (the journal keeps them current after that). */
    private suspend fun pausedShows(st: Store): Set<Int> = st.paused ?: pausedLock.withLock {
        // Rows asking at the same moment share one read, and leaving the page doesn't cut it short.
        store?.paused?.let { return@withLock it }
        if (System.currentTimeMillis() - pausedTriedAt < 60 * 60_000L) return@withLock emptySet()
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val rows = compact("sync/tracking/paused/shows")
            pausedTriedAt = System.currentTimeMillis()
            if (rows == null) { AppLog.w("wetrakr", "your paused shows couldn't be read: a new episode may bring one back"); return@withContext emptySet() }
            val ids = rows.mapNotNull { tmdbOf(it) }.toSet()
            AppLog.i("wetrakr", "paused shows read: ${ids.size}")
            storeLock.withLock { store?.let { it.paused = ids; saveStore(it) } }
            ids
        }
    }

    private val pausedLock = kotlinx.coroutines.sync.Mutex()

    /** Each show's newest episode out (its day), and until when that's good: 12 hours, or its next episode's day. */
    private val newestOut = java.util.concurrent.ConcurrentHashMap<Int, Pair<Long, java.time.LocalDate?>>()

    private suspend fun newestOutOf(show: Int, gate: kotlinx.coroutines.sync.Semaphore): java.time.LocalDate? {
        val now = System.currentTimeMillis()
        newestOut[show]?.let { (until, day) -> if (now < until) return day }
        val d = gate.withPermit { runCatching { tmdb.details(MediaType.TV, show) }.getOrNull() } ?: return null
        val day = newestDay(d.lastAired, d.nextAiring, java.time.LocalDate.now())
        val nextAt = dayOf(d.nextAiring)?.let { startOf(it) } ?: Long.MAX_VALUE
        newestOut[show] = (if (nextAt > now) minOf(now + 12 * 3_600_000L, nextAt) else now + 3_600_000L) to day
        return day
    }

    private val olderScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val olderBusy = java.util.concurrent.atomic.AtomicBoolean()

    /** Shows watched longer ago ([last]: when), looked up quietly; the rows are drawn again if one has something new. */
    private fun checkOlder(last: Map<Int, Long>) {
        if (last.isEmpty() || !olderBusy.compareAndSet(false, true)) return
        olderScope.launch {
            try {
                val gate = kotlinx.coroutines.sync.Semaphore(3)
                var found = 0
                for (some in last.entries.chunked(12)) {
                    val new: List<Boolean> = coroutineScope { some.map { e -> async { outSince(newestOutOf(e.key, gate), e.value) } }.map { it.await() } }
                    found += new.count { it }
                }
                AppLog.i("wetrakr", "older shows looked up: ${last.size}, $found with an episode out since")
                if (found > 0) onNextFound?.let { cb -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { runCatching { cb() } } }
            } finally { olderBusy.set(false) }
        }
    }

    /** The Watchlist: WeTrakr's "Planning" list, in WeTrakr's order. */
    private suspend fun planningEntries(): List<RowEntry> = synced()?.planning?.values?.toList().orEmpty()

    override suspend fun row(kind: RowKind): List<RowEntry>? {
        if (!linked) return null
        return when (kind) {
            RowKind.CONTINUE -> pausedEntries() + nextEpisodes()
            RowKind.SHOWS_NEXT -> pausedEntries().filter { it.type == MediaType.TV } + nextEpisodes()
            RowKind.MOVIES_IN_PROGRESS -> pausedEntries().filter { it.type == MediaType.MOVIE }
            RowKind.MOVIES_RECENT -> synced()?.movies?.map { (id, t) -> RowEntry(MediaType.MOVIE, id, at = t) }?.sortedByDescending { it.at }
            RowKind.SHOWS_RECENT -> synced()?.episodes?.toMap()?.mapNotNull { (show, eps) ->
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

    /** Marked watched: in the kept copy at once. A movie or show leaves Planning (WeTrakr keeps one list per title). */
    private suspend fun watchedHere(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) {
        // Marked watched ends WeTrakr's session for it: its resume point goes here too.
        playingHeld = playingHeld?.filterNot { o -> tmdbOf(o) == tmdbId && (type == MediaType.MOVIE || season == null || sxe(o) == (season to episode)) }
        if (type == MediaType.TV && (season == null || episode == null)) {
            // A season or whole show: its aired episodes (from TMDb) go in the kept copy at once, so the check
            // marks show straight away instead of after the next read (the journal doesn't say which show a
            // season mark's episodes belong to, and the next read could be minutes away). Read again soon to
            // pick up exactly what WeTrakr logged.
            val today = java.time.LocalDate.now().toString()
            val seasons = if (season != null) listOf(season)
                else runCatching { tmdb.details(MediaType.TV, tmdbId)?.seasons?.map { it.number }?.filter { it > 0 } }.getOrNull().orEmpty()
            val keys = seasons.flatMap { sn ->
                runCatching { tmdb.season(tmdbId, sn) }.getOrDefault(emptyList())
                    .filter { it.airDate.isNotBlank() && it.airDate <= today }.map { "${it.season}:${it.number}" }
            }
            if (keys.isNotEmpty()) {
                val now = System.currentTimeMillis()
                local { st ->
                    val m = st.episodes.getOrPut(tmdbId) { HashMap() }
                    keys.forEach { k -> m.putIfAbsent(k, now) }
                    st.planning.remove("t:$tmdbId")
                    st.watching += tmdbId
                }
            }
            readSoon()
            return
        }
        val now = System.currentTimeMillis()
        local { st ->
            if (type == MediaType.MOVIE) { st.movies[tmdbId] = now; st.planning.remove("m:$tmdbId") }
            else {
                st.episodes.getOrPut(tmdbId) { HashMap() }["$season:$episode"] = now
                st.planning.remove("t:$tmdbId")
                st.watching += tmdbId
            }
        }
    }

    override suspend fun markWatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        val body = if (type == MediaType.MOVIE) batch(type, item(tmdbId, "watched")) else batch(type, showPart(tmdbId, "watched", season, episode))
        val r = send("POST", "sync/tracking", body)
        // A movie or one episode is applied here at once: its plays are skipped when the journal shows them.
        // (A season or show isn't: the journal fills those in.)
        if (r.ok && (type == MediaType.MOVIE || (season != null && episode != null))) notePlays(r)
        return took("mark watched", r).also { if (it) watchedHere(type, tmdbId, season, episode) }
    }

    /** Takes every play away (rewatches too), so the title or episode leaves the history, as unwatching means. */
    override suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        val body = if (type == MediaType.MOVIE) batch(type, item(tmdbId, "watched")) else batch(type, showPart(tmdbId, "watched", season, episode))
        val ok = took("mark unwatched", send("POST", "sync/tracking/remove/all", body))
        if (ok) local { st ->
            when {
                type == MediaType.MOVIE -> st.movies.remove(tmdbId)
                season != null && episode != null -> st.episodes[tmdbId]?.remove("$season:$episode")
                season != null -> st.episodes[tmdbId]?.keys?.removeAll { it.startsWith("$season:") }
                else -> st.episodes.remove(tmdbId)
            }
            if (st.episodes[tmdbId]?.isEmpty() == true) st.episodes.remove(tmdbId)
        }
        return ok
    }

    /** Drops a paused session (its resume point) without logging a play. */
    override suspend fun clearPlayback(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) {
        if (!linked) return
        // Only when WeTrakr has a resume point for it (marking watched already ended the session).
        val has = playingHeld?.any { o -> tmdbOf(o) == tmdbId && (type == MediaType.MOVIE || season == null || sxe(o) == (season to episode)) }
        if (has == false) return
        val r = send("DELETE", "scrobble/playing", scrobbleTarget(type, tmdbId, season, episode))
        if (!r.ok && r.code != 404) AppLog.w("wetrakr", "clear resume point -> HTTP ${r.code}")
        playingHeld = playingHeld?.filterNot { o -> tmdbOf(o) == tmdbId && (type == MediaType.MOVIE || season == null || sxe(o) == (season to episode)) }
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
        val live = liveSession == liveKey(event)
        liveSession = null
        ownPlaybackAt = System.currentTimeMillis()
        if (event.progressPct < 2) { if (live) dropLive(event, already = true); return true }
        val pct = Math.round(event.progressPct.coerceIn(0.0, 100.0) * 10) / 10.0
        fun body() = scrobbleTarget(event.type, event.tmdbId, event.season, event.episode)
            .put("progress", pct).put("app_version", "ValFlix ${com.adamsbuilds.valflix.BuildConfig.VERSION_NAME}")
        // Stop: at 80% or more WeTrakr logs the play; below that it keeps the session paused there (the
        // resume point). Without a session open from this playback, start + pause make one.
        val ok = if (pct >= 80.0 || live) send("POST", "scrobble/stop", body()).also { if (pct >= 80.0 && it.ok) notePlays(it) }.ok
        else send("POST", "scrobble/start", body()).ok && send("POST", "scrobble/pause", body()).ok
        if (ok && pct >= 80.0) watchedHere(event.type, event.tmdbId, event.season, event.episode)
        // The resume point is set here (WeTrakr now has it the same), instead of reading them all again.
        if (ok) playedHere(event, if (pct >= 80.0) null else pct) else playingFor = -1
        return ok
    }

    /** A resume point as WeTrakr now has it after a stop: [pct] paused there, or gone (null, watched). */
    private fun playedHere(event: WatchEvent, pct: Double?) {
        val held = playingHeld ?: run { playingFor = -1; return }
        val mine = { o: JSONObject -> tmdbOf(o) == event.tmdbId && (event.type == MediaType.MOVIE || sxe(o) == (event.season to event.episode)) }
        val row = pct?.let {
            val o = JSONObject().put("playback", JSONObject().put("status", "paused").put("progress_percent", it).put("tracked_at", isoNow()))
            if (event.type == MediaType.MOVIE) o.put("type", "movie").put("ids", JSONObject().put("tmdb", event.tmdbId))
            else o.put("type", "episode").put("show_ids", JSONObject().put("tmdb", event.tmdbId))
                .put("season_number", event.season ?: 0).put("number", event.episode ?: 0)
        }
        playingHeld = held.filterNot(mine) + listOfNotNull(row)
        playingFor = 0
    }

    /** The title this playback opened a now-playing session for on WeTrakr. */
    @Volatile private var liveSession: String? = null
    private fun liveKey(e: WatchEvent) = "${e.type}:${e.tmdbId}:${e.season}:${e.episode}"

    /**
     * While playing: WeTrakr's Now Playing follows along. Start when playback begins, resumes or jumps
     * (a second start only moves the progress), pause when paused. The stop comes from [scrobble].
     */
    override suspend fun playing(event: WatchEvent, playing: Boolean) {
        if (!linked || event.durationMs <= 0) return
        ownPlaybackAt = System.currentTimeMillis()
        val key = liveKey(event)
        if (!playing && liveSession != key) return
        val pct = Math.round(event.progressPct.coerceIn(0.0, 99.0) * 10) / 10.0
        val body = scrobbleTarget(event.type, event.tmdbId, event.season, event.episode)
            .put("progress", pct).put("app_version", "ValFlix ${com.adamsbuilds.valflix.BuildConfig.VERSION_NAME}")
        val r = send("POST", if (playing) "scrobble/start" else "scrobble/pause", body)
        if (r.ok && playing) liveSession = key
        AppLog.i("wetrakr", "now playing: ${if (playing) "playing" else "paused"} at $pct% -> " + if (r.ok) "sent" else "HTTP ${r.code}")
    }

    /** Backed out at the very start: the now-playing session goes without logging a play. */
    override suspend fun dropLive(event: WatchEvent) = dropLive(event, already = false)

    private suspend fun dropLive(event: WatchEvent, already: Boolean) {
        if (!linked) return
        if (!already && liveSession != liveKey(event)) return
        liveSession = null
        val r = send("DELETE", "scrobble/playing", scrobbleTarget(event.type, event.tmdbId, event.season, event.episode))
        ownPlaybackAt = System.currentTimeMillis()
        AppLog.i("wetrakr", "now playing: left at the start -> " + if (r.ok || r.code == 404) "cleared" else "HTTP ${r.code}")
        // Started from the start and left: no resume point for it now (set here, not read again).
        if (r.ok || r.code == 404) playingHeld = playingHeld?.filterNot { o ->
            tmdbOf(o) == event.tmdbId && (event.type == MediaType.MOVIE || sxe(o) == (event.season to event.episode))
        } else playingFor = -1
    }

    // ---- Sync watch providers ----

    override val canSync: Boolean get() = linked
    override val resumeRequests: Int get() = 2

    /** From the library kept on the device (no requests when it's current) and the resume points. */
    override suspend fun syncRead(): SyncData? {
        val st = synced() ?: return null
        val resume = HashMap<String, Pair<Float, Long>>()
        playingRows().forEach { o ->
            val id = tmdbOf(o) ?: return@forEach
            val pct = pctOf(o) ?: return@forEach
            val at = playedAt(o)
            if (isEpisodeRow(o)) sxe(o)?.let { (sn, e) -> resume["e:$id:$sn:$e"] = pct to at } else resume["m:$id"] = pct to at
        }
        return SyncData(
            HashMap(st.movies),
            st.episodes.mapValues { (_, eps) -> eps.filterKeys { !it.startsWith("0:") } }.filterValues { it.isNotEmpty() },
            resume,
        )
    }

    /** Up to 1,000 items a request (WeTrakr takes 5,000 or 1 MB); an unknown time goes in as unknown, not today. */
    override suspend fun syncAdd(movies: Map<Int, Long>, episodes: Map<Int, Map<String, Long>>, done: (Int) -> Unit): Boolean {
        if (!linked) return false
        var sent = 0
        val batches = historyBatches(movies, episodes, 1000, { o, at -> if (at > 0) o.put("tracked_at", msToIso(at)) else o.put("tracked_at_unknown", true) }) {
            it.put("status", "watched")
        }
        for ((body, n) in batches) {
            body.optJSONArray("movies")?.let { arr -> for (i in 0 until arr.length()) arr.optJSONObject(i)?.put("status", "watched") }
            val r = send("POST", "sync/tracking", body)
            if (!took("sync: add $n watched", r) && !r.ok) return false
            sent += n; done(sent)
        }
        // The library kept here is read again in full (a few requests), rather than thousands of journal entries.
        storeLock.withLock { full(store) }
        playingStale = true
        return true
    }

    override fun syncRequests(movies: Int, episodes: Map<Int, Map<String, Long>>): Int = (movies + episodes.values.sumOf { it.size } + 999) / 1000

    // ---- Watchlist ("Planning") ----

    override val hasWatchlist = true

    override suspend fun inWatchlist(type: MediaType, tmdbId: Int): Boolean? =
        if (!linked) null else planningEntries().any { it.type == type && it.tmdbId == tmdbId }

    // ---- Drop: WeTrakr's Dropped status, movies and shows ----

    @Volatile private var droppedCache: Pair<Long, Set<String>>? = null

    override suspend fun droppedKeys(): Set<String>? {
        if (!linked) return null
        droppedCache?.let { (at, keys) -> if (System.currentTimeMillis() - at < 10 * 60_000L) return keys }
        val movies = compact("sync/tracking/dropped/movies") ?: return droppedCache?.second
        val shows = compact("sync/tracking/dropped/shows") ?: return droppedCache?.second
        val keys = (movies.mapNotNull { tmdbOf(it) }.map { "m:$it" } + shows.mapNotNull { tmdbOf(it) }.map { "t:$it" }).toSet()
        droppedCache = System.currentTimeMillis() to keys
        return keys
    }

    override suspend fun setDropped(type: MediaType, tmdbId: Int, dropped: Boolean): Boolean? {
        if (!linked) return false
        val ok = if (dropped) took("drop", send("POST", "sync/tracking", batch(type, item(tmdbId, "dropped"))))
        else took("un-drop", send("POST", "sync/tracking/remove", batch(type, item(tmdbId, "dropped"))))
        droppedCache = null
        if (ok && type == MediaType.TV) local { st -> if (dropped) st.watching -= tmdbId }
        return ok
    }

    override suspend fun addToWatchlist(type: MediaType, tmdbId: Int): Boolean {
        if (!linked) return false
        val ok = took("add to watchlist", send("POST", "sync/tracking", batch(type, item(tmdbId, "planning"))))
        if (ok) local { st ->
            val key = (if (type == MediaType.MOVIE) "m:" else "t:") + tmdbId
            st.planning.remove(key)
            // Newest first, as WeTrakr lists it.
            val rest = st.planning.toMap()
            st.planning.clear()
            st.planning[key] = RowEntry(type, tmdbId, at = System.currentTimeMillis())
            st.planning.putAll(rest)
            if (type == MediaType.MOVIE) st.movies.remove(tmdbId)
        }
        return ok
    }

    override suspend fun removeFromWatchlist(type: MediaType, tmdbId: Int): Boolean {
        if (!linked) return false
        val ok = took("remove from watchlist", send("POST", "sync/tracking/remove", batch(type, item(tmdbId, "planning"))))
        if (ok) local { st -> st.planning.remove((if (type == MediaType.MOVIE) "m:" else "t:") + tmdbId) }
        return ok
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

    /** Your lists and their titles, kept 10 minutes (each read counts against the daily allowance). */
    @Volatile private var lists: Pair<Long, List<TraktList>>? = null
    private val listItemsHeld = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Ref>>>()
    private fun listsChanged(listId: String? = null) { lists = null; if (listId != null) listItemsHeld.remove(listId) }

    // ---- Public lists: found in Search, sent with ValFlix's app key only (no sign-in, so no user's allowance) ----

    private suspend fun appGet(path: String): HttpResult =
        kotlinx.coroutines.withContext(RateGuard.AppOnly) { Http.get(base + path, headers(auth = false), timeoutSec = 30) }
            .also { log("GET (no sign-in) ${path.substringBefore('?')}", it) }

    private fun keysOf(o: JSONObject): String =
        o.keys().asSequence().joinToString { k -> o.optJSONObject(k)?.let { c -> "$k{" + c.keys().asSequence().joinToString(",") + "}" } ?: k }

    private val searchHeld = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<TraktList>>>()

    /** Public WeTrakr lists matching [query] (works without linking WeTrakr). Kept 30 minutes per search. */
    override suspend fun searchLists(query: String): List<TraktList> {
        val q = query.trim().lowercase()
        // Only for people who linked WeTrakr: each linked user adds to ValFlix's shared daily allowance, and
        // these come out of it too.
        if (!linked || q.length < 3 || clientId.isBlank()) return emptyList()
        searchHeld[q]?.takeIf { System.currentTimeMillis() - it.first < DAY }?.let { return it.second }
        val r = appGet("search?filter_type=list&q=${q.urlEncode()}&limit=20")
        if (!r.ok) return emptyList()
        sample("list search answer") { shapeOf(r) }
        val rows = rowsOf(r).orEmpty()
        rows.firstOrNull()?.let { f -> sample("list search row keys") { keysOf(f) } }
        val out = rows.mapNotNull { row ->
            val o = row.optJSONObject("list") ?: row
            val lid = o.str("id") ?: return@mapNotNull null
            if (o.optBoolean("locked")) return@mapNotNull null
            val u = o.optJSONObject("user") ?: o.optJSONObject("owner")
            val owner = u?.let { it.optJSONObject("info")?.str("username") ?: it.str("username") ?: it.optJSONObject("info")?.str("display_name") ?: it.str("display_name") ?: it.str("name") }
                ?: o.str("username") ?: ""
            val count = o.int("items_count", "total_items", "item_count", "items")
            if (count == 0) return@mapNotNull null
            val likes = o.optJSONObject("interactions")?.int("likes", "likes_count") ?: o.int("likes", "likes_count") ?: 0
            TraktList(o.optString("name").ifBlank { "Untitled list" }, owner, owner, PUBLIC + lid, count ?: 0, likes, o.optString("description"), service = id)
        }
        AppLog.i("wetrakr", "list search: ${out.size} public lists (of ${rows.size} found)")
        searchHeld[q] = System.currentTimeMillis() to out
        return out
    }

    /** A public list's first page (100 titles); the grid asks for more with [publicPage] as you scroll. */
    private suspend fun publicItems(listId: String): List<Ref> = publicPage(listId, 1)?.first.orEmpty()

    private val pagesHeld = java.util.concurrent.ConcurrentHashMap<String, Triple<Long, List<Ref>, Boolean>>()

    /** One page (100 titles) of a public list, and whether there's another. Kept a day. Null when it couldn't be read. */
    suspend fun publicPage(listId: String, page: Int): Pair<List<Ref>, Boolean>? {
        if (!listId.startsWith(PUBLIC) || page !in 1..50) return null
        val key = "$listId#$page"
        pagesHeld[key]?.takeIf { System.currentTimeMillis() - it.first < DAY }?.let { return it.second to it.third }
        val r = appGet("lists/${listId.removePrefix(PUBLIC).urlEncode()}/items/all?limit=100&page=$page")
        if (!r.ok) return null
        val rows = rowsOf(r) ?: return null
        rows.firstOrNull()?.let { f -> sample("public list item keys") { keysOf(f) } }
        val refs = rows.mapNotNull { o -> val t = kindOf(o) ?: return@mapNotNull null; tmdbOf(o)?.let { t to it } }.distinct()
        val pages = r.header("x-pagination-page-count")?.toIntOrNull() ?: 1
        val more = rows.isNotEmpty() && page < pages
        pagesHeld[key] = Triple(System.currentTimeMillis(), refs, more)
        AppLog.i("wetrakr", "public list: page $page of $pages, ${refs.size} titles")
        return refs to more
    }

    override suspend fun myLists(): List<TraktList> {
        if (!linked) return emptyList()
        lists?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000L }?.let { return it.second }
        val r = get("sync/lists")
        val rows = rowsOf(r) ?: return lists?.second.orEmpty()
        rows.firstOrNull()?.let { o -> sample("list keys") { o.keys().asSequence().joinToString() } }
        return rows.mapNotNull { o ->
            val lid = o.str("id") ?: return@mapNotNull null
            val locked = o.optBoolean("locked")
            TraktList(
                o.optString("name").ifBlank { "Untitled list" }, "", "", lid,
                o.int("items_count", "item_count", "items", "count") ?: 0, o.int("likes", "likes_count") ?: 0,
                if (locked) "Locked by WeTrakr's free plan" else o.optString("description"), service = id,
            )
        }.also { lists = System.currentTimeMillis() to it }
    }

    override suspend fun listItems(user: String, listId: String): List<Ref> {
        if (listId.startsWith(PUBLIC)) return publicItems(listId)
        if (!linked) return emptyList()
        listItemsHeld[listId]?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000L }?.let { return it.second }
        val rows = paged("sync/lists/${listId.urlEncode()}/items", maxPages = 50) ?: return listItemsHeld[listId]?.second.orEmpty()
        return rows.mapNotNull { o -> val t = kindOf(o) ?: return@mapNotNull null; tmdbOf(o)?.let { t to it } }.distinct()
            .also { listItemsHeld[listId] = System.currentTimeMillis() to it }
    }

    private fun refusal(r: HttpResult): String = when (r.code) {
        420 -> "WeTrakr's free plan is full here (${errorOf(r)})"
        426 -> "That needs WeTrakr VIP"
        else -> "WeTrakr didn't accept that (${errorOf(r)})"
    }

    override suspend fun addToList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        if (list.description == "Locked by WeTrakr's free plan") return ListResult(false, "That list is locked by WeTrakr's free plan")
        val r = send("POST", "sync/lists/${list.id.urlEncode()}/items", batch(type, item(tmdbId, null)))
        listsChanged(list.id)
        return if (took("add to list", r)) ListResult(true) else ListResult(false, refusal(r))
    }

    override suspend fun removeFromList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        val r = send("POST", "sync/lists/${list.id.urlEncode()}/items/remove", batch(type, item(tmdbId, null)))
        listsChanged(list.id)
        return if (took("remove from list", r)) ListResult(true) else ListResult(false, refusal(r))
    }

    override suspend fun createList(name: String): Pair<ListResult, TraktList?> {
        val r = send("POST", "sync/lists", JSONObject().put("name", name.take(100)).put("privacy", "private"))
        listsChanged()
        if (!r.ok) return ListResult(false, refusal(r)) to null
        val o = r.obj()
        val lid = o?.str("id") ?: o?.optJSONObject("list")?.str("id")
        val made = lid?.let { TraktList(name, "", "", it, 0, 0, "", service = id) } ?: myLists().firstOrNull { it.name == name }
        return ListResult(made != null, if (made == null) "WeTrakr made the list but didn't say which" else null) to made
    }

    companion object {
        /** Told when the quiet look at older shows found one with a new episode: the rows are due again. */
        @Volatile var onNextFound: (() -> Unit)? = null

        private fun dayOf(m: com.adamsbuilds.valflix.tmdb.AirMark?) =
            m?.airDate?.takeIf { it.isNotBlank() }?.let { runCatching { java.time.LocalDate.parse(it.take(10)) }.getOrNull() }

        private fun startOf(day: java.time.LocalDate) = day.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        /** The day of the newest episode out: TMDb's "next" one counts from its own day (TMDb can be slow to move it over). */
        internal fun newestDay(last: com.adamsbuilds.valflix.tmdb.AirMark?, next: com.adamsbuilds.valflix.tmdb.AirMark?, today: java.time.LocalDate): java.time.LocalDate? =
            dayOf(next)?.takeIf { !it.isAfter(today) } ?: dayOf(last)

        /**
         * Could an episode of [day] have come out after you last watched ([last])? The whole day counts: watching
         * one at noon doesn't rule out that evening's.
         */
        internal fun outSince(day: java.time.LocalDate?, last: Long): Boolean = day != null && startOf(day.plusDays(1)) > last

        /** The id prefix of a public list (someone else's, from Search): "public-123". */
        const val PUBLIC = "public-"
        private const val DAY = 24 * 60 * 60_000L
    }
}
