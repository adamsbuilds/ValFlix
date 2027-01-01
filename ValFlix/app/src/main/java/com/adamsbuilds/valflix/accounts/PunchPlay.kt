package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.RateGuard
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.HttpResult
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.core.urlEncode
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import org.json.JSONArray
import org.json.JSONObject

/**
 * PunchPlay.tv, signed in with a device code: history, resume points, Continue Watching, the
 * Watchlist (PunchPlay's own Watchlist list, plus titles marked "Planning") and lists, all by TMDb id. Refresh tokens rotate on every use and an old one
 * ends the whole connection, so renewals go through [SignIn]. Some response shapes aren't spelled out
 * in PunchPlay's docs, so they're read leniently and anything unexpected is written to the log.
 */
class PunchPlay(private val prefs: Prefs, private val tmdb: Tmdb) : MetaAccount, DeviceLinkable, WatchTracker, ListService {
    override val id = "punchplay"
    override val name = "PunchPlay"
    private val base = "https://punchplay.tv/api/platform/v1/"
    private val clientId get() = prefs.punchplayClientId
    private val reads = Pacer(250)
    private val writes = Pacer(600)

    override val linked: Boolean get() = prefs.str("punchplay.token").isNotBlank()
    override fun unlink() {
        prefs.remove("punchplay.token", "punchplay.refresh", "punchplay.expires", "punchplay.changes")
        changeCursor = null
        signIn.forget()
        history.drop(); inProgress.drop(); planning.drop(); collection.drop()
        watchlistId = null; noWatchlist = false; planned = emptySet()
        savedHistory = null; historyFile.delete()
    }

    override val needsRelink: Boolean get() = linked && signIn.rejected

    /** A random id made once per install (kept when unlinking), sent when linking and with each play. */
    private val deviceId: String
        get() = prefs.str("punchplay.device_id").ifBlank { java.util.UUID.randomUUID().toString().also { prefs.setNow(mapOf("punchplay.device_id" to it)) } }

    /**
     * Access tokens last an hour; refresh tokens rotate on every use. Like Red Light, a renewal that got
     * no answer isn't resent straight away (it waits a minute), so a code is never in flight twice.
     */
    private val signIn = SignIn(
        prefs, "punchplay", "PunchPlay", "punchplay.token", "punchplay.refresh", "punchplay.expires",
        earlySec = 120,
        // PunchPlay: a renewal whose answer was lost may be resent with the same code within 60 seconds
        // of the first; later than that it counts as a copied code and ends the sign-in.
        quickRetries = 3, resendWindowMs = 45_000,
        send = { code -> Http.postJsonOnce(base + "auth/refresh", JSONObject().put("client_id", clientId).put("refresh_token", code).toString()) },
        values = { o ->
            buildMap {
                put("punchplay.token", o.optString("access_token"))
                o.str("refresh_token")?.let { put("punchplay.refresh", it) }
                put("punchplay.expires", System.currentTimeMillis() / 1000 + o.optLong("expires_in", 3600))
            }
        },
        onGone = { unlink() },
    )

    private fun headers(): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Authorization" to "Bearer ${prefs.str("punchplay.token")}",
        "User-Agent" to "ValFlix/${com.adamsbuilds.valflix.BuildConfig.VERSION_NAME}",
    )

    private fun log(what: String, r: HttpResult) {
        // Requests skipped because the sign-in is gone aren't logged one by one ([SignIn] says it once).
        if (r.ok || r.body.contains("signin_expired")) return
        if (r.code == 404 && Regex("^GET lists/\\d+$").matches(what)) { AppLog.i("punchplay", "$what: that list no longer exists on PunchPlay"); return }
        AppLog.w("punchplay", "$what -> HTTP ${r.code} ${r.body.take(200)}")
    }

    private suspend fun get(path: String): HttpResult =
        signIn.call { reads.call { Http.get(base + path, headers(), timeoutSec = 30) } }.also { log("GET ${path.substringBefore('?')}", it) }

    private suspend fun send(method: String, path: String, body: JSONObject?, extra: Map<String, String> = emptyMap()): HttpResult =
        signIn.call {
            writes.call {
                // Every request carries a JSON body, a DELETE too ("{}"): PunchPlay reads one whenever the request
                // says it's JSON, and refused a bare DELETE with 400 "Invalid JSON" (marking a movie unwatched did
                // nothing, its check mark stayed).
                Http.postJson(base + path, (body ?: JSONObject()).toString(), headers() + extra, method = method)
            }
        }.also { log("$method $path", it) }

    // ---- Sign-in ----

    override val codeLinking: Boolean get() = clientId.isNotBlank()

    private val scopes = "profile:read playback:read playback:write history:read history:write lists:read lists:write ratings:read ratings:write collection:read collection:write"

    override suspend fun startDeviceLink(): DeviceCode? {
        if (clientId.isBlank()) return null
        val res = Http.postJson(base + "auth/device/code", JSONObject().put("client_id", clientId).put("scope", scopes).toString())
        val o = res.obj()
        val deviceCode = o?.str("device_code")
        if (o == null || deviceCode == null) { log("device code", res); return null }
        val userCode = o.optString("user_code")
        var reason: String? = null
        return DeviceCode(
            userCode = userCode,
            verifyUrl = o.str("verification_uri") ?: "https://punchplay.tv/activate",
            intervalSec = o.optInt("interval", 5).coerceAtLeast(3),
            expiresInSec = o.optInt("expires_in", 600),
            qrUrl = completeUrl(o, userCode, "https://punchplay.tv/activate", CodeStyle.QUERY),
            failureReason = { reason },
        ) {
            // This install's own device id and name, so PunchPlay keeps its session apart from other devices'
            // (Red Light sends them too). Sent once per poll: a resent code exchange could spend it twice.
            val body = JSONObject().put("client_id", clientId).put("device_code", deviceCode)
                .put("device_id", deviceId).put("device_name", "ValFlix on ${android.os.Build.MODEL}")
            val r = Http.postJsonOnce(base + "auth/device/token", body.toString())
            val err = r.obj()?.str("error").orEmpty()
            when {
                r.ok && r.obj()?.str("access_token") != null -> {
                    signIn.save(r.obj()!!)
                    // Which device id this link was made with (shortened), so logs from two devices show whether they share one.
                    SignIn.history(prefs, "PunchPlay", "linked with device id ${deviceId.take(4)}…${deviceId.takeLast(4)} (ValFlix on ${android.os.Build.MODEL})")
                    PollResult.DONE
                }
                err == "slow_down" || (r.code == 429 && !RateGuard.ownPause(r)) -> PollResult.SLOW_DOWN
                err.contains("expired") -> { reason = "The code expired before it was approved. Close this and try again."; PollResult.FAILED }
                err.contains("denied") -> { reason = "The sign-in was turned down on PunchPlay."; PollResult.FAILED }
                r.code == 401 && err.contains("client") -> { reason = "PunchPlay rejected ValFlix's app ($err)."; PollResult.FAILED }
                else -> PollResult.PENDING
            }
        }
    }

    override suspend fun status(): String? {
        val o = get("me/profile").obj() ?: get("me").obj() ?: return null
        return o.str("displayName") ?: o.str("username") ?: o.optJSONObject("user")?.str("username") ?: "Linked"
    }

    // ---- Reading PunchPlay's answers leniently ----

    /** The items of a list answer, whether it's a bare array or wrapped in items/data/lists/results. */
    private fun itemsOf(r: HttpResult): List<JSONObject>? = r.arr()?.objects() ?: r.obj()?.let { o ->
        (o.optJSONArray("items") ?: o.optJSONArray("data") ?: o.optJSONArray("lists") ?: o.optJSONArray("results"))?.objects()
    }

    private fun JSONObject.int(vararg keys: String): Int? = keys.firstNotNullOfOrNull { k ->
        if (has(k) && !isNull(k)) opt(k)?.toString()?.toDoubleOrNull()?.toInt() else null
    }

    private fun kindOf(o: JSONObject): MediaType {
        val k = (o.str("type") ?: o.str("kind") ?: o.str("mediaType") ?: o.str("media_type")).orEmpty().lowercase()
        return if (k == "movie") MediaType.MOVIE else MediaType.TV
    }

    private fun isEpisode(o: JSONObject) = (o.str("type") ?: o.str("kind") ?: o.str("mediaType") ?: o.str("media_type")).orEmpty().lowercase() == "episode"

    /** The movie's TMDb id, or the show's for an episode. */
    private fun titleId(o: JSONObject): Int? =
        if (isEpisode(o) || o.int("showTmdbId") != null) o.int("showTmdbId", "show_tmdb_id") ?: o.int("tmdbId", "tmdb_id")
        else o.int("tmdbId", "tmdb_id", "sourceId")

    /** TMDb's season/episode numbers (PunchPlay renumbers some anime; sourceSeason/sourceEpisode are TMDb's). */
    private fun sxe(o: JSONObject): Pair<Int, Int>? {
        val s = o.int("sourceSeason", "season", "seasonNumber") ?: return null
        val e = o.int("sourceEpisode", "episode", "episodeNumber") ?: return null
        return s to e
    }

    private fun at(o: JSONObject) = timeOf(o, "watchedAt", "updatedAt", "pausedAt", "lastWatchedAt", "createdAt")

    // ---- The library, kept briefly ----

    private class History(val movies: Map<Int, Long>, val episodes: Map<Int, Map<String, Long>>, val entries: List<JSONObject>)

    /**
     * PunchPlay's change feed (me/sync/changes): asked with the cursor from last time and limit=1, an
     * empty answer means nothing changed, so the library isn't read again. Asked at most once a minute
     * (PunchPlay allows 120 a minute). The cursor is kept across restarts; PunchPlay forgets cursors
     * after 90 days, which simply starts a new one.
     */
    @Volatile private var changeCursor: String? = null
    @Volatile private var changeStamp = 0
    @Volatile private var sampledChange = false
    private val activity = ChangeStamp(60_000L) stamp@{
        if (!linked) return@stamp null
        val known = changeCursor ?: prefs.str("punchplay.changes").ifBlank { null }
        var r = get("me/sync/changes?limit=1" + (known?.let { "&cursor=${it.urlEncode()}" } ?: ""))
        // An expired cursor: start a new one.
        if (!r.ok && known != null && r.code in listOf(400, 404, 410)) r = get("me/sync/changes?limit=1")
        val o = r.obj() ?: return@stamp null
        val changes = o.optJSONArray("changes")?.length() ?: 0
        // What one change looks like (PunchPlay's docs don't spell it out): a sample for the log, once a run,
        // so removals made on the website can later be read from the feed instead of a daily full read.
        if (changes > 0 && !sampledChange) {
            sampledChange = true
            AppLog.i("punchplay", "change feed sample: " + o.optJSONArray("changes")?.optJSONObject(0)?.toString()?.take(400))
        }
        var next = o.str("nextCursor")
        // Something changed (or a fresh start): skip to the end of the feed, so the next check starts there.
        if (changes > 0 || known == null || o.optBoolean("resetRequired")) {
            changeStamp++
            var pages = 0
            var more = o.optBoolean("hasMore")
            while (more && pages++ < 10) {
                val at = next ?: break
                val p = get("me/sync/changes?limit=500&cursor=${at.urlEncode()}").obj() ?: break
                val further = p.str("nextCursor")
                if (further != null) next = further
                more = p.optBoolean("hasMore")
            }
        }
        val end = next
        if (end != null) { changeCursor = end; prefs.set("punchplay.changes", end) }
        "punchplay:$changeStamp"
    }

    override fun freshen() = activity.drop()

    override suspend fun activityStamp(): String? = if (linked) activity.current() else null

    private val history = Cached<History>(5 * 60_000L, activity)
    private val inProgress = Cached<List<JSONObject>>(3 * 60_000L, activity)
    private val planning = Cached<List<RowEntry>>(5 * 60_000L, activity)

    /**
     * Your history is kept on the device (punchplay_history.json): PunchPlay sends it 100 entries a page,
     * which took 25 s for a big library on every start. Now only the newest pages are read, until one
     * holds an entry already kept; everything is read again once a day, so removals made on the
     * website are caught. Removals made in ValFlix are applied to the kept copy straight away.
     */
    private class SavedHistory(val entries: List<JSONObject>, val fullAt: Long)
    @Volatile private var savedHistory: SavedHistory? = null
    private val historyFile get() = java.io.File(prefs.filesDir, "punchplay_history.json")

    private fun loadSavedHistory(): SavedHistory? = runCatching {
        if (!historyFile.exists()) return null
        val o = JSONObject(historyFile.readText())
        SavedHistory(o.optJSONArray("entries")?.objects().orEmpty(), o.optLong("fullAt"))
    }.getOrNull()

    private fun keepHistory(sv: SavedHistory) {
        savedHistory = sv
        runCatching {
            historyFile.writeText(JSONObject().put("fullAt", sv.fullAt)
                .put("entries", JSONArray().apply { sv.entries.forEach { put(it) } }).toString())
        }
    }

    /** Takes entries off the kept copy after ValFlix removed them on PunchPlay. */
    private fun forgetHistory(gone: (JSONObject) -> Boolean) {
        val sv = savedHistory ?: return
        keepHistory(SavedHistory(sv.entries.filterNot(gone), sv.fullAt))
    }

    private fun historyKey(e: JSONObject): String =
        e.str("id") ?: "${titleId(e)}|${sxe(e)}|${at(e)}"

    private fun historyOf(entries: List<JSONObject>): History {
        val movies = HashMap<Int, Long>()
        val episodes = HashMap<Int, HashMap<String, Long>>()
        entries.forEach { e ->
            val id = titleId(e) ?: return@forEach
            if (isEpisode(e)) sxe(e)?.let { (s, n) -> episodes.getOrPut(id) { HashMap() }["$s:$n"] = maxOf(episodes[id]?.get("$s:$n") ?: 0L, at(e)) }
            else movies[id] = maxOf(movies[id] ?: 0L, at(e))
        }
        return History(movies, episodes, entries)
    }

    private suspend fun hist(): History? = if (!linked) null else history.get {
        val kept = savedHistory ?: loadSavedHistory()
        val full = kept == null || System.currentTimeMillis() - kept.fullAt > 24 * 3600_000L
        val known: Set<String> = if (full) emptySet() else kept!!.entries.mapTo(HashSet()) { historyKey(it) }
        val fresh = mutableListOf<JSONObject>()
        var cursor: String? = null
        var pages = 0
        var met = false
        do {
            val r = get("me/history?limit=100" + (cursor?.let { "&cursor=${it.urlEncode()}" } ?: ""))
            // Every page or none: a history cut short would take check marks away.
            val o = r.obj() ?: return@get null
            for (e in o.optJSONArray("items")?.objects().orEmpty()) {
                if (historyKey(e) in known) { met = true; break }
                fresh += e
            }
            if (met) break
            cursor = o.str("nextCursor")
        } while (cursor != null && ++pages < 150)
        // Cut off before the end on a full read: not kept as complete, so the next read goes through it all again.
        val cut = !met && cursor != null
        val sv = if (met) SavedHistory(fresh + kept!!.entries, kept.fullAt) else SavedHistory(fresh, if (cut) 0L else System.currentTimeMillis())
        keepHistory(sv)
        AppLog.i("punchplay", if (met) "history: ${fresh.size} new entries, the rest kept on the device" else "history: read in full, ${fresh.size} entries")
        historyOf(sv.entries)
    }

    private suspend fun progressItems(): List<JSONObject> = if (!linked) emptyList() else inProgress.get {
        itemsOf(get("playback/in-progress"))
    }.orEmpty()

    private fun changed() { history.drop(); inProgress.drop() }

    /**
     * The next history read goes through all of it. A sync adds entries with their old watch dates, which
     * PunchPlay files among the old ones, not at the top: the usual read (newest pages until one it already
     * has) stopped on the first page and missed them, so the same items were offered again on every check.
     */
    private fun readAllNext() {
        val sv = savedHistory ?: loadSavedHistory() ?: return
        keepHistory(SavedHistory(sv.entries, 0L))
    }

    override suspend fun watchedMovieIds(): Set<Int>? = hist()?.movies?.keys

    /** Every show's watched episodes in one go, so Home's show cards get check marks without opening each show. */
    override val listsWatchedShows: Boolean get() = linked

    override suspend fun watchedShows(): Map<Int, Set<String>>? =
        hist()?.episodes?.mapValues { (_, eps) -> eps.keys.filter { !it.startsWith("0:") }.toSet() }?.filterValues { it.isNotEmpty() }

    override suspend fun lastWatched(): Map<Int, Long> =
        hist()?.episodes?.mapValues { (_, eps) -> eps.values.maxOrNull() ?: 0L }?.filterValues { it > 0 }.orEmpty()

    override suspend fun showWatchedEpisodes(tmdbId: Int, imdbId: String?): Set<String>? =
        hist()?.episodes?.get(tmdbId)?.keys ?: if (linked) emptySet() else null

    // ---- Sync watch providers ----

    override val canSync: Boolean get() = linked

    /** From the history already kept here, with its times, and the in-progress titles. */
    override suspend fun syncRead(): SyncData? {
        val h = hist() ?: return null
        val resume = HashMap<String, Pair<Float, Long>>()
        progressItems().forEach { o ->
            val id = titleId(o) ?: return@forEach
            val pct = pctOf(o) ?: return@forEach
            val at = timeOf(o, "updatedAt", "updated_at", "lastWatchedAt", "pausedAt")
            if (kindOf(o) == MediaType.MOVIE && !isEpisode(o)) resume["m:$id"] = pct to at
            else sxe(o)?.let { (sn, e) -> resume["e:$id:$sn:$e"] = pct to at }
        }
        // Episodes only where the entry names its show (showTmdbId). One without it falls back to its own
        // tmdbId, which isn't a show's id (an anime film filed as an episode, or the episode's own id): copied
        // to other accounts that came out as unrelated shows (Soccer Aid, Journal Editorial Report…).
        val episodes = HashMap<Int, HashMap<String, Long>>()
        var noShow = 0
        // Each one listed once (title, the id it would have been filed under, season x episode): these are the
        // shows earlier syncs could have copied elsewhere by mistake, so the log says exactly how many.
        val listed = HashSet<String>()
        h.entries.filter { isEpisode(it) }.forEach { e ->
            val show = e.int("showTmdbId", "show_tmdb_id") ?: run {
                noShow++
                val id = e.int("tmdbId", "tmdb_id")
                val line = "\"${e.str("showTitle") ?: e.str("title") ?: "?"}\" filed as show $id, ${sxe(e)?.let { (a, b) -> "S${a}E$b" } ?: "no number"}"
                if (listed.add(line) && listed.size <= 60) AppLog.i("sync", "PunchPlay: left out $line (an episode with no show id)")
                return@forEach
            }
            val (sn, n) = sxe(e) ?: return@forEach
            if (sn == 0) return@forEach
            val m = episodes.getOrPut(show) { HashMap() }
            m["$sn:$n"] = maxOf(m["$sn:$n"] ?: 0L, at(e))
        }
        if (noShow > 0) AppLog.i("sync", "PunchPlay: $noShow episode entries without a show id left out (${listed.map { it.substringAfter("filed as show ").substringBefore(",") }.distinct().size} different ids)")
        return SyncData(h.movies, episodes, resume)
    }

    /**
     * Up to 100 movies and episodes a request, through PunchPlay's bulk history write (sync/history), about 30 of
     * those a minute. Each item comes back with its own answer (inserted, updated, skipped as already there,
     * deferred while PunchPlay looks the title up, or invalid with a reason). If PunchPlay won't take bulk writes
     * at all, what's left goes the older way, one movie or one season a request.
     */
    override suspend fun syncAdd(movies: Map<Int, Long>, episodes: Map<Int, Map<String, Long>>, done: (Int) -> Unit): Boolean {
        if (!linked) return false
        data class Item(val movie: Int?, val show: Int?, val key: String, val at: Long, val json: JSONObject)
        val items = ArrayList<Item>()
        fun stamp(o: JSONObject, at: Long) = if (at > 0) o.put("watched_at", msToIso(at)) else o.put("date_unknown", true)
        movies.forEach { (id, at) ->
            items += Item(id, null, "m:$id", at, stamp(JSONObject().put("tmdb_id", id).put("kind", "movie"), at)
                .put("client_item_id", "vf-history-m-$id-${if (at > 0) at / 1000 else "unknown"}"))
        }
        episodes.forEach { (show, eps) ->
            eps.forEach { (k, at) ->
                val p = k.split(":"); val sn = p.getOrNull(0)?.toIntOrNull() ?: return@forEach; val en = p.getOrNull(1)?.toIntOrNull() ?: return@forEach
                if (en < 1) return@forEach
                items += Item(null, show, k, at, stamp(JSONObject().put("tmdb_id", show).put("kind", "episode").put("season", sn).put("episode", en), at)
                    .put("client_item_id", "vf-history-e-$show-$sn-$en-${if (at > 0) at / 1000 else "unknown"}"))
            }
        }
        var sent = 0
        var failed = 0
        val reasons = LinkedHashMap<String, Int>()
        var fellBack = false
        try {
            val batches = items.chunked(BULK_MAX)
            for ((i, batch) in batches.withIndex()) {
                if (fellBack) break
                val body = JSONObject().put("items", JSONArray().apply { batch.forEach { put(it.json) } })
                val key = "vf-" + java.util.UUID.randomUUID().toString()
                var r: HttpResult? = null
                for (attempt in 0 until 6) {
                    r = send("POST", "sync/history", body, mapOf("Idempotency-Key" to key))
                    if (r.ok) break
                    val wait = when {
                        r.code == 429 -> r.header("retry-after")?.trim()?.toLongOrNull() ?: 20L
                        r.code == 409 && r.body.contains("request_in_progress") -> r.header("retry-after")?.trim()?.toLongOrNull() ?: 3L
                        r.code >= 500 -> 5L
                        else -> break
                    }
                    kotlinx.coroutines.delay(wait.coerceIn(2L, 120L) * 1000 + 500)
                }
                val res = r!!
                if (!res.ok) {
                    // Not taken at all. The first time, PunchPlay may not offer bulk writes (or not to this app):
                    // the rest goes one movie or one season at a time instead. Later, this batch is counted lost.
                    if (i == 0 && res.code in listOf(400, 403, 404, 405, 501)) {
                        AppLog.w("punchplay", "sync: bulk history write refused (HTTP ${res.code}), sending one at a time instead")
                        fellBack = true
                        break
                    }
                    failed += batch.size
                    reasons["HTTP ${res.code}"] = (reasons["HTTP ${res.code}"] ?: 0) + batch.size
                    continue
                }
                val o = res.obj()
                val results = o?.optJSONArray("results")
                val seen = HashSet<Int>()
                results?.objects()?.forEach { row ->
                    val idx = row.optInt("index", -1).takeIf { it in batch.indices } ?: return@forEach
                    seen += idx
                    val status = row.optString("status")
                    val reason = row.optString("reason")
                    if (status in OK_STATUSES && !(status == "deferred" && reason == "resolver_unavailable")) sent++
                    else {
                        failed++
                        val why = listOf(status.ifBlank { "invalid" }, reason).filter { it.isNotBlank() }.joinToString(": ")
                        reasons[why] = (reasons[why] ?: 0) + 1
                        if (failed <= 20) AppLog.i("sync", "PunchPlay didn't take ${batch[idx].let { b -> b.movie?.let { "movie $it" } ?: "show ${b.show} ${b.key}" }} ($why)")
                    }
                }
                // A reply without per-item answers: the request went through, so its items count as taken.
                if (results == null) sent += batch.size
                else batch.indices.filter { it !in seen }.forEach { _ -> failed++; reasons["no answer"] = (reasons["no answer"] ?: 0) + 1 }
                AppLog.i("sync", "PunchPlay bulk ${i + 1}/${batches.size}: ${batch.size} sent" +
                    listOf("inserted", "updated", "skipped", "deferred", "invalid").mapNotNull { k -> o?.optInt(k, -1)?.takeIf { it >= 0 }?.let { "$k $it" } }
                        .joinToString(", ", prefix = " (", postfix = ")").takeIf { it != " ()" }.orEmpty())
                done(sent)
                if (i < batches.lastIndex) kotlinx.coroutines.delay(BULK_GAP_MS)
            }
        } finally { changed(); readAllNext() }
        if (reasons.isNotEmpty()) AppLog.w("punchplay", "sync: $failed not taken (" + reasons.entries.joinToString(", ") { "${it.key} ×${it.value}" } + ")")
        if (!fellBack) return failed == 0
        return oneByOne(movies, episodes, done)
    }

    /**
     * Drop: PunchPlay's title status (Dropped; un-dropping sets Watching), for movies and shows, through
     * the same bulk write as history. PunchPlay's own Continue Watching leaves dropped titles out; drops
     * made elsewhere aren't read back (ValFlix keeps its own note of the ones it made).
     */
    override suspend fun setDropped(type: MediaType, tmdbId: Int, dropped: Boolean): Boolean? {
        if (!linked) return false
        val row = JSONObject().put("kind", if (type == MediaType.MOVIE) "movie" else "show").put("tmdb_id", tmdbId)
            .put("show_status", if (dropped) "DROPPED" else "WATCHING")
        val r = send("POST", "sync/ratings", JSONObject().put("items", JSONArray().put(row)),
            mapOf("Idempotency-Key" to "vf-" + java.util.UUID.randomUUID().toString()))
        val status = r.obj()?.optJSONArray("results")?.optJSONObject(0)?.optString("status").orEmpty()
        val ok = r.ok && (status.isBlank() || status in OK_STATUSES)
        if (!ok) AppLog.w("punchplay", "${if (dropped) "drop" else "un-drop"} ${row.optString("kind")} $tmdbId -> HTTP ${r.code} ${status.ifBlank { r.body.take(160) }}")
        changed()
        return ok
    }

    /** The older way: one movie, or one show's season, a request (with the title's name, from TMDb). */
    private suspend fun oneByOne(movies: Map<Int, Long>, episodes: Map<Int, Map<String, Long>>, done: (Int) -> Unit): Boolean {
        var sent = 0
        var failed = 0
        // PunchPlay allows about one write a second (it answered 429 after ~60 a minute): one a second, and a
        // "too many" is waited out and the same one sent again (it used to be skipped, so most seasons were lost).
        suspend fun patient(path: String, body: JSONObject): Boolean {
            repeat(6) {
                val r = send("POST", path, body)
                if (r.ok) return true
                if (r.code != 429) return false
                val wait = (r.header("retry-after")?.trim()?.toLongOrNull() ?: 20L).coerceIn(2L, 120L)
                kotlinx.coroutines.delay(wait * 1000 + 500)
            }
            return false
        }
        try {
            for ((id, at) in movies) {
                val (title, year) = titleInfo(MediaType.MOVIE, id)
                val body = JSONObject().put("title", title).put("watchedAt", msToIso(if (at > 0) at else System.currentTimeMillis()))
                    .apply { year?.let { put("year", it) } }
                if (patient("title/movie/$id/history", body)) { sent++; done(sent) } else failed++
                kotlinx.coroutines.delay(1_000)
            }
            for ((show, eps) in episodes) {
                val (title, year) = titleInfo(MediaType.TV, show)
                val bySeason = eps.entries.mapNotNull { (k, at) -> k.split(":").takeIf { it.size == 2 }?.let { p -> p[0].toIntOrNull()?.let { sn -> p[1].toIntOrNull()?.let { e -> Triple(sn, e, at) } } } }
                    .groupBy { it.first }
                for ((sn, list) in bySeason) {
                    val info = runCatching { tmdb.season(show, sn) }.getOrDefault(emptyList()).associateBy { it.number }
                    val newest = list.maxOf { it.third }
                    val body = JSONObject().put("title", title).put("watchedAt", msToIso(if (newest > 0) newest else System.currentTimeMillis()))
                        .apply { year?.let { put("year", it) } }
                        .put("episodes", JSONArray().apply {
                            list.forEach { (_, en, _) ->
                                val e = info[en]
                                put(JSONObject().put("episodeNumber", en).apply {
                                    e?.let { put("name", it.name).put("airDate", it.airDate); if (it.runtime > 0) put("runtime", it.runtime) }
                                })
                            }
                        })
                    if (patient("title/show/$show/season/$sn/watch", body)) { sent += list.size; done(sent) } else failed++
                    kotlinx.coroutines.delay(1_000)
                }
            }
        } finally { changed() }
        if (failed > 0) AppLog.w("punchplay", "sync: $failed requests not taken")
        return failed == 0
    }

    override fun syncRequests(movies: Int, episodes: Map<Int, Map<String, Long>>): Int =
        (movies + episodes.values.sumOf { it.size } + BULK_MAX - 1) / BULK_MAX

    private companion object {
        /** PunchPlay's most items in one bulk write. */
        const val BULK_MAX = 100
        /** It allows about 30 bulk writes a minute: a little over 2 s apart stays under that. */
        const val BULK_GAP_MS = 2_200L
        val OK_STATUSES = setOf("inserted", "updated", "skipped", "deferred", "removed")
    }

    /** Percent watched of an in-progress item. */
    private fun pctOf(o: JSONObject): Float? {
        o.optDouble("progress", Double.NaN).takeIf { !it.isNaN() }?.let { return (if (it <= 1.0) it * 100 else it).toFloat() }
        val pos = o.int("progressSeconds", "positionSeconds") ?: return null
        val dur = o.int("durationSeconds") ?: return null
        return if (dur > 0) pos * 100f / dur else null
    }

    override suspend fun playbackProgress(): Map<String, Float>? {
        if (!linked) return null
        val out = HashMap<String, Float>()
        progressItems().forEach { o ->
            val id = titleId(o) ?: return@forEach
            val pct = pctOf(o) ?: return@forEach
            if (kindOf(o) == MediaType.MOVIE && !isEpisode(o)) out["m:$id"] = pct
            else sxe(o)?.let { (s, e) -> out["e:$id:$s:$e"] = pct }
        }
        return out
    }

    // ---- Rows ----

    override val rowKinds = setOf(
        RowKind.CONTINUE, RowKind.SHOWS_NEXT, RowKind.MOVIES_IN_PROGRESS, RowKind.MOVIES_RECENT,
        RowKind.SHOWS_RECENT, RowKind.WATCHLIST_MOVIES, RowKind.WATCHLIST_SHOWS,
        RowKind.COLLECTION_MOVIES, RowKind.COLLECTION_SHOWS,
    )

    private suspend fun pausedEntries(): List<RowEntry> = progressItems().mapNotNull { o ->
        val id = titleId(o) ?: return@mapNotNull null
        val pct = pctOf(o) ?: return@mapNotNull null
        if (pct < 2f || pct > 92f) return@mapNotNull null
        if (!isEpisode(o) && kindOf(o) == MediaType.MOVIE) RowEntry(MediaType.MOVIE, id, progress = pct, at = at(o))
        else sxe(o)?.let { (s, e) -> RowEntry(MediaType.TV, id, s, e, pct, at(o)) }
    }

    /** PunchPlay's own Continue Watching: the next episode of each show you're watching. */
    private suspend fun nextEpisodes(): List<RowEntry> = itemsOf(get("me/continue-watching")).orEmpty().mapNotNull { o ->
        val show = o.int("showTmdbId", "tmdbId", "tmdb_id") ?: o.optJSONObject("show")?.int("tmdbId", "tmdb_id") ?: return@mapNotNull null
        val s = o.int("nextSeason") ?: return@mapNotNull null
        val e = o.int("nextEpisode") ?: return@mapNotNull null
        RowEntry(MediaType.TV, show, s, e, null, at(o))
    }

    /** PunchPlay's Watchlist is a list of its own, flagged isWatchlist in your lists; its id, once found. */
    @Volatile private var watchlistId: String? = null
    /** Set once your lists have been read and none was the Watchlist, so they aren't read again for it. */
    @Volatile private var noWatchlist = false
    private suspend fun watchlistListId(): String? = watchlistId ?: if (noWatchlist) null else run {
        if (myLists().isNotEmpty() && watchlistId == null) noWatchlist = true
        watchlistId
    }

    /** Titles marked "Planning" (how ValFlix kept the watchlist before it read PunchPlay's own Watchlist). */
    @Volatile private var planned: Set<Ref> = emptySet()

    /**
     * Your watchlist: the titles on PunchPlay's Watchlist (the one its website shows), plus any marked
     * "Planning", so nothing added by an older ValFlix drops out of sight. All or nothing, like history.
     */
    private suspend fun planningEntries(): List<RowEntry> = if (!linked) emptyList() else planning.get {
        val out = mutableListOf<RowEntry>()
        watchlistListId()?.let { wid ->
            val r = get("lists/$wid")
            val detail = r.obj()?.let { it.optJSONObject("data") ?: it.optJSONObject("list") ?: it } ?: return@get null
            detail.optJSONArray("items")?.objects()?.forEach { o ->
                val tid = o.int("tmdbId", "sourceId") ?: return@forEach
                out += RowEntry(kindOf(o), tid, at = timeOf(o, "addedAt", "createdAt"))
            }
        }
        val plan = mutableSetOf<Ref>()
        var page = 1
        while (page <= 10) {
            val o = get("me/watch-status?status=PLANNING&pageSize=100&page=$page").obj() ?: return@get null
            o.optJSONArray("items")?.objects()?.forEach { e ->
                val tid = e.int("tmdbId") ?: return@forEach
                val ref = kindOf(e) to tid
                plan += ref
                if (out.none { it.type == ref.first && it.tmdbId == tid }) out += RowEntry(ref.first, tid, at = timeOf(e, "updatedAt"))
            }
            if (!o.optBoolean("hasMore")) break
            page++
        }
        planned = plan
        out
    }.orEmpty()

    override suspend fun row(kind: RowKind): List<RowEntry>? {
        if (!linked) return null
        return when (kind) {
            RowKind.CONTINUE -> pausedEntries() + nextEpisodes()
            RowKind.SHOWS_NEXT -> pausedEntries().filter { it.type == MediaType.TV } + nextEpisodes()
            RowKind.MOVIES_IN_PROGRESS -> pausedEntries().filter { it.type == MediaType.MOVIE }
            RowKind.MOVIES_RECENT -> hist()?.movies?.map { (id, t) -> RowEntry(MediaType.MOVIE, id, at = t) }?.sortedByDescending { it.at }
            RowKind.SHOWS_RECENT -> hist()?.episodes?.mapNotNull { (show, eps) ->
                // Latest watched; among episodes watched at the same moment (history brought in at once), the furthest.
                val (last, t) = eps.entries.maxWithOrNull(compareBy<Map.Entry<String, Long>>({ it.value },
                    { it.key.substringBefore(':').toIntOrNull() ?: 0 }, { it.key.substringAfter(':').toIntOrNull() ?: 0 })) ?: return@mapNotNull null
                val (s, e) = last.split(":").map { it.toInt() }
                RowEntry(MediaType.TV, show, s, e, null, t)
            }?.sortedByDescending { it.at }
            RowKind.WATCHLIST_MOVIES -> planningEntries().filter { it.type == MediaType.MOVIE }
            RowKind.WATCHLIST_SHOWS -> planningEntries().filter { it.type == MediaType.TV }
            RowKind.COLLECTION_MOVIES -> collectionEntries().filter { it.type == MediaType.MOVIE }
            RowKind.COLLECTION_SHOWS -> collectionEntries().filter { it.type == MediaType.TV }
            else -> null
        }
    }

    // ---- Watchlist ("Planning") ----

    override val hasWatchlist = true
    private fun typePath(type: MediaType) = if (type == MediaType.MOVIE) "movie" else "show"

    override suspend fun inWatchlist(type: MediaType, tmdbId: Int): Boolean? =
        if (!linked) null else planningEntries().any { it.type == type && it.tmdbId == tmdbId }

    /** Adds to PunchPlay's Watchlist (the list its website shows); "Planning" only if that list can't be found. */
    override suspend fun addToWatchlist(type: MediaType, tmdbId: Int): Boolean {
        if (!linked) return false
        val wid = watchlistListId()
            ?: return send("PATCH", "title/${typePath(type)}/$tmdbId/interact", JSONObject().put("showStatus", "PLANNING")).ok.also { planning.drop() }
        val body = JSONObject().put("kind", typePath(type)).put("sourceId", tmdbId).put("title", titleInfo(type, tmdbId).first)
        return send("POST", "lists/$wid/items", body).ok.also { planning.drop() }
    }

    /** Takes the title off PunchPlay's Watchlist, and clears a "Planning" mark on it if it has one. */
    override suspend fun removeFromWatchlist(type: MediaType, tmdbId: Int): Boolean {
        if (!linked) return false
        planningEntries()
        var ok = true
        watchlistListId()?.let { wid ->
            listEntries(wid).firstOrNull { it.first == (type to tmdbId) }?.second?.let { itemId ->
                ok = send("DELETE", "lists/$wid/items/$itemId", null).ok
            }
        }
        if ((type to tmdbId) in planned)
            ok = send("PATCH", "title/${typePath(type)}/$tmdbId/interact", JSONObject().put("showStatus", JSONObject.NULL)).ok && ok
        planning.drop()
        return ok
    }

    // ---- Watched / unwatched / progress ----

    private suspend fun titleInfo(type: MediaType, tmdbId: Int): Pair<String, Int?> {
        val d = runCatching { tmdb.details(type, tmdbId) }.getOrNull()
        return (d?.item?.title ?: "") to d?.item?.year?.toIntOrNull()
    }

    override suspend fun markWatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        val (title, year) = titleInfo(type, tmdbId)
        val now = java.time.Instant.now().toString()
        if (type == MediaType.MOVIE) {
            val body = JSONObject().put("title", title).put("watchedAt", now).apply { year?.let { put("year", it) } }
            return send("POST", "title/movie/$tmdbId/history", body).ok.also { changed() }
        }
        val eps = if (season != null && episode != null) {
            runCatching { tmdb.season(tmdbId, season) }.getOrDefault(emptyList()).filter { it.number == episode }
        } else AiredEpisodes.forMark(tmdb, tmdbId, season)
        if (eps.isEmpty()) return false
        val ok = eps.groupBy { it.season }.map { (s, list) ->
            val body = JSONObject().put("title", title).put("watchedAt", now).apply { year?.let { put("year", it) } }
                .put("episodes", JSONArray().apply {
                    list.forEach { e -> put(JSONObject().put("episodeNumber", e.number).put("name", e.name).put("airDate", e.airDate).apply { if (e.runtime > 0) put("runtime", e.runtime) }) }
                })
            send("POST", "title/show/$tmdbId/season/$s/watch", body).ok
        }.all { it }
        changed()
        return ok
    }

    override suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (!linked) return false
        val ok = when {
            type == MediaType.MOVIE -> send("DELETE", "title/movie/$tmdbId/history", null).ok
                .also { if (it) forgetHistory { e -> titleId(e) == tmdbId && !isEpisode(e) } }
            // One episode: remove its own history entries.
            season != null && episode != null -> {
                val entries = hist()?.entries.orEmpty().filter { titleId(it) == tmdbId && isEpisode(it) && sxe(it) == (season to episode) }
                entries.mapNotNull { it.int("id") }.map { send("DELETE", "watch-history/$it", null).ok }.all { it }
                    .also { if (it) forgetHistory { e -> titleId(e) == tmdbId && isEpisode(e) && sxe(e) == (season to episode) } }
            }
            season != null -> send("DELETE", "title/show/$tmdbId/season/$season/watch", null).ok
                .also { if (it) forgetHistory { e -> titleId(e) == tmdbId && isEpisode(e) && sxe(e)?.first == season } }
            else -> {
                val seasons = hist()?.episodes?.get(tmdbId)?.keys?.map { it.substringBefore(':').toInt() }?.distinct().orEmpty()
                seasons.map { send("DELETE", "title/show/$tmdbId/season/$it/watch", null).ok }.all { it }
                    .also { if (it) forgetHistory { e -> titleId(e) == tmdbId && isEpisode(e) } }
            }
        }
        changed()
        return ok
    }

    override suspend fun clearPlayback(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) {
        if (!linked) return
        progressItems().filter { o ->
            titleId(o) == tmdbId && (type == MediaType.MOVIE || season == null || sxe(o) == (season to episode))
        }.mapNotNull { it.int("id") }.forEach { send("DELETE", "playback/in-progress/$it", null) }
        changed()
    }

    /** When playback stops: PunchPlay keeps the resume point, or logs a watch once it's past the credits. */
    override suspend fun scrobble(event: WatchEvent): Boolean {
        if (!linked) return false
        if (event.progressPct < 2) return true
        val (title, year) = titleInfo(event.type, event.tmdbId)
        val watched = event.progressPct >= 90
        val session = "valflix-${event.type.path}-${event.tmdbId}-${event.season ?: 0}-${event.episode ?: 0}-${System.currentTimeMillis()}"
        val body = JSONObject()
            .put("event_id", java.util.UUID.randomUUID().toString())
            .put("event_created_at", System.currentTimeMillis())
            .put("media_type", if (event.type == MediaType.MOVIE) "movie" else "episode")
            .put("title", title)
            .put("tmdb_id", event.tmdbId)
            .put("playback_session_id", session)
            .put("progress", Math.round((event.progressPct / 100.0).coerceIn(0.0, 1.0) * 10000) / 10000.0)
            .put("watched", watched)
            .put("watched_threshold", 0.9)
            .put("client_version", "ValFlix ${com.adamsbuilds.valflix.BuildConfig.VERSION_NAME}")
            .put("device_id", deviceId)
        // PunchPlay needs the length (and position) in seconds to keep a resume point. A resume point copied by
        // Sync watch providers has only a percentage: the length comes from TMDb's runtime (PunchPlay refused it
        // without one, "duration_seconds must be greater than zero").
        var durationMs = event.durationMs
        var positionMs = event.positionMs
        if (durationMs <= 0 && !watched) {
            val minutes = runCatching {
                if (event.type == MediaType.MOVIE) tmdb.details(MediaType.MOVIE, event.tmdbId)?.runtime ?: 0
                else tmdb.season(event.tmdbId, event.season ?: 1).firstOrNull { it.number == event.episode }?.runtime?.takeIf { it > 0 }
                    ?: tmdb.details(MediaType.TV, event.tmdbId)?.runtime ?: 0
            }.getOrDefault(0)
            if (minutes <= 0) {
                AppLog.i("punchplay", "resume point for ${event.type.path} ${event.tmdbId} not sent: TMDb has no runtime for it")
                return false
            }
            durationMs = minutes * 60_000L
            positionMs = (durationMs * event.progressPct / 100.0).toLong()
        }
        if (durationMs > 0) {
            body.put("duration_seconds", durationMs / 1000)
            body.put("position_seconds", (if (watched) durationMs else positionMs) / 1000)
        }
        year?.let { body.put("year", it) }
        if (event.type == MediaType.TV) body.put("season", event.season).put("episode", event.episode)
        val ok = send("POST", "playback/stop", body).ok
        changed()
        return ok
    }

    // ---- Collection ----

    private val collection = Cached<List<RowEntry>>(10 * 60_000L, activity)

    /** Titles in your PunchPlay collection (needs the collection permission: relink PunchPlay once if it's missing). */
    private suspend fun collectionEntries(): List<RowEntry> = if (!linked) emptyList() else collection.get {
        val out = mutableListOf<RowEntry>()
        var cursor: String? = null
        var pages = 0
        do {
            val r = get("me/collection?limit=100" + (cursor?.let { "&cursor=${it.urlEncode()}" } ?: ""))
            val items = itemsOf(r) ?: return@get null
            items.forEach { o ->
                val tid = o.int("tmdbId", "sourceId", "tmdb_id") ?: o.optJSONObject("title")?.int("tmdbId", "sourceId") ?: return@forEach
                out += RowEntry(kindOf(o), tid, at = timeOf(o, "collectedAt", "addedAt", "createdAt", "updatedAt"))
            }
            cursor = r.obj()?.str("nextCursor")
        } while (cursor != null && ++pages < 30)
        out.distinctBy { it.type to it.tmdbId }
    }.orEmpty()

    // ---- Lists ----

    override val canLike = false
    override val canCreate = true

    override fun isWatchlist(list: TraktList): Boolean = list.id == watchlistId

    override suspend fun myLists(): List<TraktList> {
        if (!linked) return emptyList()
        // Lists come 100 at a time; nextCursor says there are more.
        val all = mutableListOf<JSONObject>()
        var cursor: String? = null
        var pages = 0
        do {
            val r = get("me/lists?limit=100" + (cursor?.let { "&cursor=${it.urlEncode()}" } ?: ""))
            all += itemsOf(r) ?: break
            cursor = r.obj()?.str("nextCursor")
        } while (cursor != null && ++pages < 10)
        return all.mapNotNull { o ->
            val lid = o.str("id") ?: return@mapNotNull null
            goneLists -= lid
            // PunchPlay's own flag is isDynamicList; lists synced from elsewhere carry externalSource.
            if (o.optBoolean("isWatchlist")) watchlistId = lid
            val readOnly = o.optBoolean("isDynamicList") || o.optBoolean("isDynamic") || o.str("externalSource") != null
            TraktList(
                o.optString("name").ifBlank { "Untitled list" }, "", "", lid,
                o.int("itemCount", "itemsCount", "count") ?: 0, 0,
                if (readOnly) "Read-only list" else "", service = id,
            )
        }
    }

    /**
     * A list's titles. An ordinary list sends them inline with the list itself (GET lists/{id}, "items");
     * only a dynamic list has an items address of its own (GET lists/{id}/items, paged by offset).
     * Asking a normal list's items address answers "not found", which is why lists opened empty.
     */
    private suspend fun listEntries(listId: String): List<Pair<Ref, String?>> {
        val r = get("lists/$listId")
        // A list deleted on PunchPlay: remembered, so it isn't asked for again this run.
        if (r.code == 404) { goneLists += listId; return emptyList() }
        val detail = r.obj()?.let { it.optJSONObject("data") ?: it.optJSONObject("list") ?: it } ?: return emptyList()
        val out = mutableListOf<Pair<Ref, String?>>()
        fun take(items: List<JSONObject>) = items.forEach { o ->
            val tid = o.int("tmdbId", "sourceId", "tmdb_id") ?: o.optJSONObject("title")?.int("tmdbId", "sourceId") ?: return@forEach
            out += (kindOf(o) to tid) to o.str("id")
        }
        // A dynamic list (filled by PunchPlay from filters) is read page by page from its items address.
        if (!detail.optBoolean("isDynamicList")) take(detail.optJSONArray("items")?.objects().orEmpty())
        else {
            var offset: Int? = 0
            var pages = 0
            while (offset != null && pages++ < 20) {
                val page = get("lists/$listId/items?limit=500&offset=$offset").obj() ?: break
                take(page.optJSONArray("items")?.objects().orEmpty())
                offset = page.int("nextOffset")
            }
        }
        val count = detail.int("itemCount")
        if (count != null && out.size < count) AppLog.i("punchplay", "list $listId: got ${out.size} of $count titles")
        return out
    }

    /** Lists PunchPlay says no longer exist (deleted there). */
    private val goneLists = java.util.Collections.synchronizedSet(HashSet<String>())

    override suspend fun listItems(user: String, listId: String): List<Ref> =
        if (listId in goneLists) emptyList() else listEntries(listId).map { it.first }.distinct()

    override suspend fun addToList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        if (list.description == "Read-only list") return ListResult(false, "That list can't be changed from here")
        val body = JSONObject().put("kind", typePath(type)).put("sourceId", tmdbId).put("title", titleInfo(type, tmdbId).first)
        val r = send("POST", "lists/${list.id}/items", body)
        return if (r.ok) ListResult(true) else ListResult(false, r.obj()?.str("message") ?: "PunchPlay didn't accept that (error ${r.code})")
    }

    override suspend fun removeFromList(list: TraktList, type: MediaType, tmdbId: Int): ListResult {
        val itemId = listEntries(list.id).firstOrNull { it.first == (type to tmdbId) }?.second
            ?: return ListResult(false, "PunchPlay couldn't find that title on ${list.name}")
        val r = send("DELETE", "lists/${list.id}/items/$itemId", null)
        return if (r.ok) ListResult(true) else ListResult(false, r.obj()?.str("message") ?: "PunchPlay didn't accept that (error ${r.code})")
    }

    override suspend fun createList(name: String): Pair<ListResult, TraktList?> {
        val r = send("POST", "lists", JSONObject().put("name", name.take(100)).put("isPublic", false))
        if (!r.ok) return ListResult(false, r.obj()?.str("message") ?: "PunchPlay didn't accept that (error ${r.code})") to null
        val o = r.obj()
        val lid = o?.str("id") ?: o?.optJSONObject("list")?.str("id")
        val made = lid?.let { TraktList(name, "", "", it, 0, 0, "", service = id) } ?: myLists().firstOrNull { it.name == name }
        return ListResult(made != null, if (made == null) "PunchPlay made the list but didn't say which" else null) to made
    }
}
