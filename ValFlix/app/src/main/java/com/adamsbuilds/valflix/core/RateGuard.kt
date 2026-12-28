package com.adamsbuilds.valflix.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps ValFlix from flooding the services it talks to. Every request goes through here (see [Http]):
 *
 * - Each known service has its own lane: a cap on requests at once and a short gap between them
 *   (a longer one for writes), set to stay inside that service's published limits.
 * - When a service answers "too many requests" (HTTP 429), the whole service is paused for as long as
 *   it asks (Retry-After or its reset time). A short pause is waited out; during a longer one requests
 *   are answered at once with a 429 of our own, so screens keep what they already have instead of
 *   hammering the service. One toast says so (once per pause), and the log says why.
 * - Where a service reports how many requests are left (X-RateLimit-Remaining), ValFlix slows down as
 *   that runs low, so a 429 rarely happens at all.
 * - A daily allowance that's used up (Simkl, MDBList) pauses that service until it's back and says so.
 *
 * Unknown hosts (add-ons, indexers) get no lane, only the pause after a 429.
 */
object RateGuard {
    /**
     * A service's limits: requests at once, the gap between reads and between writes, and optionally a cap
     * on reads within a rolling window ([windowMax] every [windowMs]) for services that count that way.
     */
    class Lane(
        val service: String, val parallel: Int, readGapMs: Long, writeGapMs: Long,
        val windowMs: Long = 0L, val windowMax: Int = 0,
        /**
         * The gaps follow what the service says each account may send (WeTrakr: RateLimit-Limit per minute,
         * so a VIP member is paced to VIP's limits and a free account to the free ones).
         */
        val followsLimit: Boolean = false,
    ) {
        @Volatile var readGapMs: Long = readGapMs
        @Volatile var writeGapMs: Long = writeGapMs
        /** The per-minute limits last applied ([followsLimit]), so a change is logged once. */
        @Volatile internal var seenReadLimit = 0L
        @Volatile internal var seenWriteLimit = 0L
        internal val permits = Semaphore(parallel)
        internal val gapLock = Mutex()
        @Volatile internal var next = 0L
        /** When each read in the current window was sent (oldest first). */
        internal val sent = ArrayDeque<Long>()
        /** Extra gap while the service says it's running low. */
        @Volatile internal var slowUntil = 0L
    }

    private val lanes: List<Pair<String, Lane>> = listOf(
        // Trakt: 500 reads every 5 minutes (per user signed in; per IP otherwise) and 1 write a second;
        // bursts trip Cloudflare's block (1015). Reads are kept to 450 a window, leaving room to spare.
        "api.trakt.tv" to Lane("Trakt", 4, 120, 1000, windowMs = 300_000L, windowMax = 450),
        // Simkl: 10 reads and 1 write a second, one request at a time on its uncached (sync) calls.
        "api.simkl.com" to Lane("Simkl", 1, 110, 1100),
        // MDBList: a daily allowance (1,000 a day on free accounts); about 3 reads a second.
        "api.mdblist.com" to Lane("MDBList", 2, 300, 1000),
        // PunchPlay: 300 reads and 120 writes a minute per user (60 a minute on /me/lists); kept to 240 reads.
        "punchplay.tv" to Lane("PunchPlay", 3, 250, 550),
        // WeTrakr: per user once signed in, 200 reads and 60 writes a minute on a free account, far more on VIP
        // (ValFlix's key is a production key, so VIP limits apply). Starts at the free pace and follows the
        // RateLimit-Limit WeTrakr sends back.
        "api.wetrakr.com" to Lane("WeTrakr", 3, 330, 1100, followsLimit = true),
        // Real-Debrid: 250 a minute, refused requests count too.
        "api.real-debrid.com" to Lane("Real-Debrid", 3, 250, 250),
        // TorBox: 300 a minute per key.
        "api.torbox.app" to Lane("TorBox", 3, 210, 210),
        "premiumize.me" to Lane("Premiumize", 3, 120, 120),
        "api.alldebrid.com" to Lane("AllDebrid", 3, 120, 120),
        "offcloud.com" to Lane("Offcloud", 3, 120, 120),
        // Plex's own site (signing in, the list of servers), a few requests a day; no limits are published. The
        // servers themselves aren't on it.
        "plex.tv" to Lane("Plex", 2, 250, 250),
        // OpenSubtitles: about 5 a second per IP; downloads have a daily allowance of their own.
        "api.opensubtitles.com" to Lane("OpenSubtitles", 2, 220, 220),
        // TVmaze: 20 calls every 10 seconds per IP; kept to about 18.
        "api.tvmaze.com" to Lane("TVmaze", 2, 550, 550),
        // TMDb: its CDN allows about 50 requests a second and 20 connections per IP; kept to 40 in any second,
        // sent at once (a page's cards load together) rather than spaced out, which slowed rows down.
        "api.themoviedb.org" to Lane("TMDb", 16, 0, 0, windowMs = 1_000L, windowMax = 40),
    )

    /** [readsOnly]: our own hold on reads (a full window); writes have their own limit and still go. */
    private class Pause(val until: Long, val reason: String, val daily: Boolean, val readsOnly: Boolean = false) {
        /** When a request was last let through to see if a daily pause is over early (WeTrakr). */
        @Volatile var probedAt: Long = System.currentTimeMillis()
    }
    private val pauses = ConcurrentHashMap<String, Pause>()
    private val told = ConcurrentHashMap<String, Long>()
    @Volatile private var app: Context? = null

    fun init(context: Context) { app = context.applicationContext }

    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host?.lowercase() }.getOrNull().orEmpty()

    private fun laneFor(host: String): Lane? =
        lanes.firstOrNull { (h, _) -> host == h || host.endsWith(".$h") }?.second

    /** Whether [url] is one of the known services (one with a lane), not an add-on or a website. */
    fun isService(url: String): Boolean = laneFor(hostOf(url)) != null

    /** The service name a host belongs to (its own host when it has no lane). */
    fun serviceOf(url: String): String { val h = hostOf(url); return laneFor(h)?.service ?: h }

    /**
     * Marks requests sent with the app's key only, no user signed in (WeTrakr's public lists): they count
     * against the app, not a user, so they're counted, limited and paused apart ("WeTrakr app").
     */
    object AppOnly : kotlin.coroutines.AbstractCoroutineContextElement(AppOnlyKey)
    object AppOnlyKey : kotlin.coroutines.CoroutineContext.Key<AppOnly>

    /** Runs one request for [url] inside its service's limits. */
    suspend fun run(url: String, write: Boolean, send: suspend () -> HttpResult): HttpResult {
        val host = hostOf(url)
        val lane = laneFor(host)
        val appOnly = kotlin.coroutines.coroutineContext[AppOnlyKey] != null
        val key = (lane?.service ?: host) + if (appOnly && lane != null) " app" else ""
        // The sign-in addresses (WeTrakr's /oauth/…) aren't held by a pause: linking again, or renewing the
        // sign-in, must still work while the account's own allowance is used up.
        val signIn = "/oauth/" in url
        // Paused: wait a short pause out, answer a long one at once. A WeTrakr daily pause lets one request
        // through every 30 minutes: its allowance can be given back early (the developer can reset it).
        var probe: Pause? = null
        if (!signIn) pauses[key]?.takeIf { !(write && it.readsOnly) }?.let { p ->
            val now = System.currentTimeMillis()
            val left = p.until - now
            if (left > 0) {
                val tryNow = key.startsWith("WeTrakr") && p.daily && synchronized(p) {
                    (now - p.probedAt >= PROBE_MS).also { if (it) p.probedAt = now }
                }
                if (tryNow) {
                    probe = p
                    AppLog.i("limits", "$key: paused (${p.reason}), trying one request to see if it's back")
                } else {
                    if (left > 2_500) return paused(key, p, left)
                    delay(left)
                    pauses.remove(key, p)
                }
            } else pauses.remove(key, p)
        }
        val tried = probe
        if (tried != null) {
            val r = run2(url, write, lane, key, signIn, send)
            if (r.code != 429 && !quotaRefusal(key, r) && r.code != -1) {
                pauses.remove(key, tried)
                AppLog.i("limits", "$key: answering again (HTTP ${r.code}), pause ended early")
            }
            return r
        }
        return run2(url, write, lane, key, signIn, send)
    }

    private suspend fun run2(url: String, write: Boolean, lane: Lane?, key: String, signIn: Boolean, send: suspend () -> HttpResult): HttpResult {
        // The sign-in addresses (WeTrakr's /oauth/…) have limits of their own (5 codes in 15 minutes), not the account's.
        val accountLimits = !signIn
        if (lane == null) return after(key, null, write, send())
        if (key in counted) count(key, url, write)
        return lane.permits.withPermit {
            val gap = if (write) lane.writeGapMs else lane.readGapMs
            val slow = if (System.currentTimeMillis() < lane.slowUntil) 1_000L else 0L
            var full = 0L
            val wait = lane.gapLock.withLock {
                val now = System.currentTimeMillis()
                var slot = maxOf(now, lane.next)
                // A rolling window (Trakt): when it's full, the next read waits for the oldest to drop out, or,
                // if that's more than a moment away, is answered at once like a pause (screens keep what they have).
                if (!write && lane.windowMax > 0) {
                    while (lane.sent.isNotEmpty() && lane.sent.first() <= slot - lane.windowMs) lane.sent.removeFirst()
                    if (lane.sent.size >= lane.windowMax) {
                        slot = maxOf(slot, lane.sent.first() + lane.windowMs)
                        if (slot - now > 2_500) { full = slot; return@withLock 0L }
                    }
                    lane.sent.addLast(slot)
                }
                lane.next = slot + maxOf(gap, slow)
                slot - now
            }
            if (full > 0) {
                val left = full - System.currentTimeMillis()
                val p = Pause(full, "${lane.windowMax} reads in ${lane.windowMs / 60_000} minutes, holding back", daily = false, readsOnly = true)
                if (pauses.putIfAbsent(key, p) == null) AppLog.w("limits", "$key: ${p.reason} for ${left / 1000} s")
                return@withPermit paused(key, p, left)
            }
            if (wait > 0) delay(wait)
            val first = after(key, lane, write, send(), accountLimits)
            // A burst refusal with a short wait: wait it out once and try again (reads only).
            if (first.code == 429 && !write) {
                val p = pauses[key]
                val left = (p?.until ?: 0L) - System.currentTimeMillis()
                if (p != null && !p.daily && left in 1..2_500) {
                    delay(left)
                    pauses.remove(key, p)
                    return@withPermit after(key, lane, write, send(), accountLimits)
                }
            }
            first
        }
    }

    /** The last 50-request step of each daily allowance that was logged. */
    private val allowanceSeen = ConcurrentHashMap<String, Long>()

    /** Services with a daily allowance, whose requests are counted by address for the log report. */
    private val counted = setOf("Simkl", "MDBList", "WeTrakr", "WeTrakr app")
    private val requestCounts = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()

    private fun count(service: String, url: String, write: Boolean) {
        val path = runCatching { java.net.URI(url).path }.getOrNull().orEmpty().trim('/')
            .split('/').filter { it.isNotBlank() }.take(3)
            .joinToString("/") { if (it.any(Char::isDigit)) "#" else it }
        val name = (if (write) "send " else "") + path.ifBlank { "/" }
        requestCounts.getOrPut(service) { ConcurrentHashMap() }.merge(name, 1, Int::plus)
    }

    /**
     * "Simkl: 14 this run (sync/activities 5, sync/all-items/movies 3, …)" for each counted service. Simkl
     * doesn't count /redirect or the title and episode lookups against the allowance; they're listed anyway.
     */
    fun requestSummary(): List<String> = requestCounts.entries.sortedBy { it.key }.map { (svc, m) ->
        "$svc: ${m.values.sum()} this run (" + m.entries.sortedByDescending { it.value }.joinToString { "${it.key} ${it.value}" } + ")"
    }

    /** Each daily allowance as last seen: requests left, of how many, when (for the log report). */
    private val allowanceNow = ConcurrentHashMap<String, Triple<Long, Long, Long>>()

    /** "Simkl 412 of 500 left (2 min ago)" for each daily allowance seen this run. */
    fun allowances(): List<String> = allowanceNow.entries.sortedBy { it.key }.map { (k, v) ->
        val mins = (System.currentTimeMillis() - v.third) / 60_000L
        "$k ${v.first}${if (v.second > 0) " of ${v.second}" else ""} left (${if (mins < 1) "just now" else "$mins min ago"})"
    }

    private val limitNamesLogged = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /**
     * Requests left today for [service] as last seen this run (Sync watch providers checks there's room):
     * Simkl and MDBList their own, WeTrakr the smaller of ValFlix's shared allowance and this user's part.
     * Null when unknown (no daily allowance, or not seen yet).
     */
    fun leftToday(service: String): Long? = when (service) {
        "WeTrakr" -> listOfNotNull(allowanceNow["WeTrakr shared"]?.first, allowanceNow["WeTrakr yours"]?.first).minOrNull()
        else -> allowanceNow[service]?.first
    }

    /** WeTrakr's shared pool for all ValFlix users as last seen: left, of how many (when it says). */
    @Volatile private var appPool: Pair<Long, Long?>? = null

    /** Whether ValFlix's shared WeTrakr allowance is nearly gone (under 10%, or 400 when the total isn't sent). */
    fun wetrakrPoolLow(): Boolean = appPool?.let { (left, of) -> left <= (of?.takeIf { it > 0 }?.div(10) ?: 400L) } ?: false

    /** The last refusal or error each service gave (for saying why a link didn't come). */
    private class Problem(val at: Long, val text: String)
    private val problems = ConcurrentHashMap<String, Problem>()

    /** What [service] last refused or failed with, if that happened after [since] (epoch ms). */
    fun problemSince(service: String, since: Long): String? =
        problems[service]?.takeIf { it.at >= since }?.text

    /** Reads what the answer says about the service's limits. */
    private fun after(key: String, lane: Lane?, write: Boolean, r: HttpResult, accountLimits: Boolean = true): HttpResult {
        val now = System.currentTimeMillis()
        // A service-wide trouble (no answer, refused, busy, down) is kept to explain empty rows; a "not found" or
        // "not allowed" is about one address only, so it isn't pinned on every row of that service.
        if (!r.ok && r.code !in setOf(400, 404, 405, 409, 422))
            problems[key] = Problem(now, if (r.code == -1) "no answer (${r.body.take(100)})" else "HTTP ${r.code} ${r.body.replace('\n', ' ').take(140)}")
        // Running low: slow this service down until its window resets. Trakt reports it as one JSON header
        // (X-Ratelimit: {"limit":500,"remaining":12,"until":"…"}), the others as separate headers.
        val traktLimits = r.header("x-ratelimit")?.takeIf { it.trimStart().startsWith("{") }
            ?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
        // WeTrakr uses the standard names without X- ("RateLimit-Limit: 200", sometimes "200;w=60").
        fun lead(h: String) = r.header(h)?.trim()?.takeWhile { it.isDigit() }?.toLongOrNull()
        val remaining = r.header("x-ratelimit-remaining")?.toLongOrNull()
            ?: traktLimits?.optLong("remaining", -1L)?.takeIf { it >= 0 }
            ?: lead("ratelimit-remaining")
        val limit = r.header("x-ratelimit-limit")?.toLongOrNull()
            ?: traktLimits?.optLong("limit", 0L)?.takeIf { it > 0 }
            ?: lead("ratelimit-limit")
        // A lane that follows the account's limit: space requests to fit it, with 10% to spare.
        if (lane != null && lane.followsLimit && accountLimits && key == lane.service && limit != null && limit in 1..100_000) {
            val gap = (60_000.0 * 1.1 / limit).toLong().coerceIn(40L, 2_000L)
            val was = if (write) lane.seenWriteLimit else lane.seenReadLimit
            if (was != limit) {
                if (write) { lane.seenWriteLimit = limit; lane.writeGapMs = gap } else { lane.seenReadLimit = limit; lane.readGapMs = gap }
                AppLog.i("limits", "${lane.service}: ${if (write) "writes" else "reads"} allowed $limit a minute for this account, spacing them ${gap} ms")
            }
        }
        // WeTrakr's daily allowances, kept for the log report and logged every 50 used (and on each new run):
        // the account's own (X-Quota-*), ValFlix's shared pool for all its users (X-App-Quota-*: 300 per
        // linked user, at least 4,000) and this user's part of it (X-App-User-Quota-*).
        if (lane != null) {
            fun daily(prefix: String, label: String, what: String) {
                val left = r.header("$prefix-remaining")?.trim()?.toLongOrNull() ?: return
                val of = r.header("$prefix-limit")?.trim()?.toLongOrNull()
                allowanceNow[label] = Triple(left, of ?: -1L, now)
                if (prefix == "x-app-quota" && key == "WeTrakr") appPool = left to of
                val step = left / 50
                val was = allowanceSeen.put(label, step)
                if (was == null || was != step) AppLog.i("limits", "$label: $left${of?.let { " of $it" } ?: ""} requests left today $what")
            }
            if (key == "WeTrakr app") {
                // The app's own requests (no user): whatever daily counts they carry, logged under their own names.
                daily("x-quota", "WeTrakr app", "for requests without a sign-in")
                daily("x-app-quota", "WeTrakr app shared", "(seen on a request without a sign-in)")
                if (limitNamesLogged.add(key)) AppLog.i("limits", "WeTrakr app limit headers: " +
                    r.headers.entries.filter { (k, _) -> "quota" in k || "ratelimit" in k || k == "retry-after" }
                        .sortedBy { it.key }.joinToString { "${it.key}: ${it.value}" })
            } else daily("x-quota", if (key == "WeTrakr") "WeTrakr account (not enforced)" else lane.service, "for this account")
            if (key == "WeTrakr") {
                daily("x-app-quota", "WeTrakr shared", "for all ValFlix users together")
                daily("x-app-user-quota", "WeTrakr yours", "for this user in ValFlix")
                // Once a run: which limit headers WeTrakr sends (names only), in case they change.
                if (limitNamesLogged.add(lane.service)) AppLog.i("limits", "WeTrakr limit headers: " +
                    r.headers.keys.map { it.lowercase() }.filter { "quota" in it || "ratelimit" in it || it == "retry-after" }.sorted().joinToString())
            }
        }
        if (traktLimits != null && !r.ok) AppLog.w("limits", "${lane?.service ?: key} limits: $traktLimits")
        // Daily allowances (Simkl, MDBList): logged every 50 used, and on each new run, so a log shows how
        // fast it goes and when something else (another device or app on the same account) used some.
        if (lane != null && remaining != null && limit != null && limit in 1..100_000 && lane.service in setOf("Simkl", "MDBList")) {
            allowanceNow[lane.service] = Triple(remaining, limit, System.currentTimeMillis())
            val step = remaining / 50
            val was = allowanceSeen.put(lane.service, step)
            if (was == null || was != step) AppLog.i("limits", "${lane.service}: $remaining of $limit requests left today")
        }
        if (lane != null && remaining != null && limit != null && limit > 0 && remaining <= maxOf(3L, limit / 20)) {
            val reset = resetAt(r) ?: traktLimits?.optString("until")?.let { u ->
                runCatching { java.time.Instant.parse(u).toEpochMilli() }.getOrNull()
            } ?: (now + 60_000)
            if (lane.slowUntil < now) AppLog.w("limits", "${lane.service}: $remaining of $limit requests left, slowing down")
            lane.slowUntil = reset
        }
        if (r.code != 429 && !quotaRefusal(key, r)) return r
        // A refused sign-in call doesn't pause the account's requests (or the other way round).
        if (!accountLimits) return r
        val body = r.body.take(300)
        val daily = isDaily(key, r)
        // WeTrakr: every limit header it sent with the refusal, so a log shows which limit it was.
        if (key.startsWith("WeTrakr")) AppLog.w("limits", "$key refused (HTTP ${r.code}) · " +
            r.headers.entries.filter { (k, _) -> k.lowercase().let { "quota" in it || "ratelimit" in it || it == "retry-after" } }
                .sortedBy { it.key.lowercase() }.joinToString { "${it.key.lowercase()}: ${it.value}" }.ifBlank { "no limit headers" })
        val waitMs = when {
            daily -> retryAfterMs(r) ?: r.header("x-quota-reset")?.trim()?.toLongOrNull()?.times(1000)
                ?: resetAt(r)?.minus(now) ?: untilMidnightEastern()
            // Simkl's per-second burst: about a second (its Retry-After is only for the daily allowance).
            key == "Simkl" && body.contains("rate_limit") -> 1_000L
            else -> retryAfterMs(r) ?: resetAt(r)?.minus(now)
                // Cloudflare's 1015 (Trakt) gives no time: a minute.
                ?: if (body.contains("1015")) 60_000L else 10_000L
        }.coerceIn(1_000L, 24 * 3_600_000L)
        val reason = if (daily) wetrakrWhich(key, r) ?: "daily allowance used up" else "too many requests (HTTP ${r.code}${if (body.contains("1015")) ", Cloudflare 1015" else ""})"
        pauses[key] = Pause(now + waitMs, reason, daily)
        AppLog.w("limits", "$key: $reason, paused ${waitMs / 1000} s" + (if (write) " (a write)" else "") +
            " · ${body.replace('\n', ' ').take(160)}")
        if (waitMs > 2_500) tell(key, daily, reason)
        return r
    }

    /** Which WeTrakr allowance ran out, when its headers say. */
    private fun wetrakrWhich(key: String, r: HttpResult): String? {
        if (key != "WeTrakr") return null
        return when {
            r.header("x-app-quota-remaining")?.trim() == "0" || r.body.contains("APP_QUOTA_EXCEEDED") -> SHARED
            // The account's own X-Quota is a test count WeTrakr doesn't enforce yet: only this user's part of ValFlix's.
            r.header("x-app-user-quota-remaining")?.trim() == "0" -> OWN
            else -> null
        }
    }
    private const val SHARED = "ValFlix's shared daily allowance used up"
    private const val OWN = "this account's daily allowance used up"
    private const val PROBE_MS = 30 * 60_000L

    /** MDBList answers a used-up daily allowance with 429 or 403 and a message saying so. */
    private fun quotaRefusal(key: String, r: HttpResult): Boolean =
        key == "MDBList" && r.code in listOf(403, 429) && r.body.contains("limit", ignoreCase = true) &&
            (r.body.contains("api", ignoreCase = true) || r.body.contains("request", ignoreCase = true))

    private fun isDaily(key: String, r: HttpResult): Boolean = when (key) {
        "Simkl" -> r.body.contains("user_limit_exceeded") || r.body.contains("app_limit_exceeded")
        "MDBList" -> quotaRefusal(key, r) || r.body.contains("daily", ignoreCase = true)
        // WeTrakr's daily allowances (ValFlix's shared pool: 300 per linked user, at least 4,000; each user's
        // part of it; and each account's own), reset at midnight UTC.
        // (The account's own X-Quota is a test count WeTrakr doesn't enforce: an account at 0 still gets answers.)
        "WeTrakr", "WeTrakr app" -> r.body.contains("QUOTA_EXCEEDED") ||
            r.header("x-app-quota-remaining")?.trim() == "0" || r.header("x-app-user-quota-remaining")?.trim() == "0" ||
            (retryAfterMs(r) ?: 0L) > 3_600_000L
        "OpenSubtitles" -> r.body.contains("download", ignoreCase = true) && r.body.contains("limit", ignoreCase = true)
        else -> false
    }

    private fun retryAfterMs(r: HttpResult): Long? =
        r.header("retry-after")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.times(1000)

    /** X-RateLimit-Reset, as epoch seconds (PunchPlay) or seconds from now (small numbers). */
    private fun resetAt(r: HttpResult): Long? {
        val v = (r.header("x-ratelimit-reset") ?: r.header("ratelimit-reset"))?.trim()?.takeWhile { it.isDigit() || it == '.' }?.toDoubleOrNull()?.toLong() ?: return null
        return if (v > 1_000_000_000L) v * 1000 else System.currentTimeMillis() + v * 1000
    }

    /** Simkl's daily allowances reset at midnight US Eastern. */
    private fun untilMidnightEastern(): Long {
        val zone = java.time.ZoneId.of("America/New_York")
        val now = java.time.ZonedDateTime.now(zone)
        return java.time.Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(zone)).toMillis()
    }

    private fun paused(key: String, p: Pause, left: Long): HttpResult {
        problems[key] = Problem(System.currentTimeMillis(), "paused, ${p.reason}")
        return HttpResult(
            429,
            """{"error":"paused","message":"$key asked ValFlix to wait (${p.reason}); ${left / 1000} s left"}""",
            mapOf("retry-after" to ((left + 999) / 1000).toString()),
        )
    }

    /** Whether [r] is ValFlix's own "wait" answer during a pause, not the service's. */
    fun ownPause(r: HttpResult): Boolean = r.code == 429 && r.body.startsWith("{\"error\":\"paused\"")

    /** Whether [service] is paused right now (for screens that want to say so). */
    fun isPaused(service: String): Boolean = (pauses[service]?.until ?: 0L) > System.currentTimeMillis()

    /** Set while Sync watch providers writes: services being written to don't pop up "busy" messages. */
    @Volatile var quiet = false

    /** One toast per pause (at most one every 10 minutes per service). */
    private fun tell(key: String, daily: Boolean, reason: String = "") {
        if (quiet && !daily) return
        val now = System.currentTimeMillis()
        if (now - (told[key] ?: 0L) < 10 * 60_000L) return
        told[key] = now
        val text = when {
            daily && key == "OpenSubtitles" -> "OpenSubtitles' daily download limit is reached. Sign in to OpenSubtitles in Settings for more."
            daily && key == "WeTrakr app" -> "WeTrakr's public lists are unavailable until " +
                java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(pauses[key]?.until ?: now)) + "."
            daily && key == "WeTrakr" -> {
                val at = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(pauses[key]?.until ?: now))
                when (reason) {
                    SHARED -> "ValFlix's shared WeTrakr allowance for today is used up. It resets by $at; WeTrakr rows catch up then."
                    OWN -> "Your WeTrakr account's daily limit is reached. It resets by $at; WeTrakr rows catch up then."
                    else -> "WeTrakr has paused ValFlix's requests until $at. WeTrakr rows catch up then."
                }
            }
            daily -> "$key's daily limit is reached. It resumes tomorrow; your saved data is shown meanwhile."
            else -> "$key is busy right now, showing your saved data."
        }
        val c = app ?: return
        Handler(Looper.getMainLooper()).post { runCatching { Toast.makeText(c, text, Toast.LENGTH_LONG).show() } }
    }
}
