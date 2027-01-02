package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

/** A show's episodes on TVmaze (no sign-in). One show at a time (RateGuard spaces the requests). */
object TvMaze {
    private const val API = "https://api.tvmaze.com"
    private const val KEEP = 30 * 60_000L
    private val cache = ConcurrentHashMap<Int, Pair<Long, JSONArray>>()
    private val ids = ConcurrentHashMap<Int, Int>()
    private val gate = Mutex()

    private suspend fun ask(path: String) = Http.get("$API/$path", timeoutSec = 10)

    /** Null when it couldn't be asked; empty when TVmaze doesn't have the show. */
    suspend fun episodes(tmdb: Tmdb, tmdbId: Int): JSONArray? = gate.withLock {
        cache[tmdbId]?.let { (at, eps) -> if (System.currentTimeMillis() - at < KEEP) return@withLock eps }
        val (imdb, tvdb) = tmdb.showIds(tmdbId)
        val lookup = imdb?.let { "imdb=$it" } ?: tvdb?.let { "thetvdb=$it" } ?: return@withLock null
        val show = ask("lookup/shows?$lookup")
        if (show.code == 404) return@withLock JSONArray().also { cache[tmdbId] = System.currentTimeMillis() to it }
        if (!show.ok) return@withLock null
        val id = runCatching { JSONObject(show.body).optInt("id") }.getOrNull()?.takeIf { it > 0 } ?: return@withLock null
        ids[tmdbId] = id
        val res = ask("shows/$id/episodes")
        if (!res.ok) return@withLock null
        runCatching { JSONArray(res.body) }.getOrNull()?.also { cache[tmdbId] = System.currentTimeMillis() to it }
    }

    /**
     * A streaming show's episodes as a TV channel airs them: TVmaze keeps those in lists of their own, with the time the
     * show's own list doesn't have (Harry Potter: HBO Max without a time, HBO at 8 PM). Each names the episode it is. Ask
     * [episodes] first. Null when it couldn't be asked.
     */
    suspend fun onTv(tmdbId: Int): List<JSONArray>? = gate.withLock {
        val id = ids[tmdbId] ?: return@withLock null
        val res = ask("shows/$id/alternatelists")
        if (!res.ok) return@withLock null
        val lists = runCatching { JSONArray(res.body) }.getOrNull() ?: return@withLock null
        premieres(lists).map { list ->
            val eps = ask("alternatelists/$list/alternateepisodes?embed=episodes")
            if (!eps.ok) return@withLock null
            runCatching { JSONArray(eps.body) }.getOrNull() ?: return@withLock null
        }
    }

    /** The lists that are about when it's first on somewhere, a TV channel's before a streaming service's; not DVD orders, and two at most. */
    fun premieres(lists: JSONArray): List<Int> = (0 until lists.length()).mapNotNull { lists.optJSONObject(it) }
        .filter { !it.optBoolean("dvd_release") && !it.optBoolean("verbatim_order") && (it.optBoolean("broadcast_premiere") || it.optBoolean("streaming_premiere")) }
        .sortedByDescending { it.optBoolean("broadcast_premiere") }
        .mapNotNull { it.optInt("id").takeIf { id -> id > 0 } }.take(2)
}

/**
 * Episodes you can already stream though TMDb still dates them later. TMDb usually has the TV channel's date,
 * and some services put an episode out days before (AMC+, Paramount+). TVmaze often has the earlier one.
 *
 * Only ever makes an episode available sooner, never later, and only once the earlier date has come. TMDb's own
 * season answers get the earlier date (see [Tmdb.earlyDates]), so everything that asks "is it out?" agrees.
 * A watch provider won't name such an episode as your next one yet, so for shows you're caught up on it's
 * worked out here ([ready]) and added to Next Episode and Continue Watching. It stays there past the official
 * date too, and so does any other episode that came out since you last watched the show ([justOut]): a provider can take days to name it, or never do,
 * and the show would be gone from the rows just when everyone has the episode.
 */
class EarlyAir(private val prefs: Prefs, private val tmdb: Tmdb) {
    /** What's known of a show: when TMDb and TVmaze were last asked, TMDb's next episode date, and its newest episode out. */
    private data class Known(val tmdbAt: Long, val next: String, val season: Int, val ended: Boolean, val mazeAt: Long,
        val last: String = "", val lastEpisode: String = "")
    data class Ready(val season: Int, val episode: Int)

    private val known = ConcurrentHashMap<Int, Known>()
    /** Show -> episodes out early, with the earlier date. */
    private val early = ConcurrentHashMap<Int, Map<Pair<Int, Int>, Tmdb.EarlyOut>>()
    /** Your next episode in shows where it's out early or just came out, and the watch provider that was worked out for. */
    @Volatile private var ready: Pair<String, Map<Int, Ready>> = "" to emptyMap()
    @Volatile private var checking = false
    /** Asked for again while a check was running: done once more after it, with these. */
    @Volatile private var again: Pair<String, Map<Int, Set<String>>>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val file get() = java.io.File(prefs.filesDir, "early_air.json")

    /** Something new to show in the rows (shows whose dates changed). */
    @Volatile var onChange: ((Set<Int>) -> Unit)? = null

    /** When you last watched each show, by the watch provider. */
    var lastWatched: suspend () -> Map<Int, Long> = { emptyMap() }
    /** What follows the last episode you watched, and its date, kept with what that was worked out from: most checks look nothing up. */
    private class After(val from: String, val season: Int, val number: Int, val date: String)
    private val after = ConcurrentHashMap<Int, After>()

    init { load() }

    fun dates(tmdbId: Int): Map<Pair<Int, Int>, Tmdb.EarlyOut> = early[tmdbId].orEmpty()

    /** Next episodes to add for [provider], leaving out any in [watched] by now. */
    fun ready(provider: String, watched: Map<Int, Set<String>>): Map<Int, Ready> =
        ready.takeIf { it.first == provider }?.second.orEmpty()
            .filter { (id, r) -> "${r.season}:${r.episode}" !in watched[id].orEmpty() }

    /**
     * Looks through the shows you watch, in the background: which have an episode due soon (TMDb), and is it
     * out already (TVmaze)? Each show is asked about at most every so often, so most runs ask nothing.
     */
    fun check(provider: String, watched: Map<Int, Set<String>>) {
        if (watched.isEmpty()) return
        if (checking) { again = provider to watched; return }
        checking = true
        scope.launch {
            try {
                run(provider, watched)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w("early", "check failed: ${e.javaClass.simpleName} ${e.message.orEmpty().take(120)}")
            } finally {
                checking = false
                again?.let { (p, w) -> again = null; check(p, w) }
            }
        }
    }

    private suspend fun run(provider: String, watched: Map<Int, Set<String>>) {
        val started = System.currentTimeMillis()
        val gate = Semaphore(4)
        val due = watched.keys.filter { tmdbDue(it) }
        coroutineScope { due.map { id -> async { gate.withPermit { askTmdb(id) } } }.awaitAll() }
        val soon = watched.keys.filter { soon(it) }
        val changed = HashSet<Int>()
        var asked = 0
        for (id in soon) {
            if (!mazeDue(id)) continue
            asked++
            if (askMaze(id)) changed += id
        }
        val before = ready
        val today = LocalDate.now()
        val seenAt = runCatching { lastWatched() }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyMap())
        // What was added before stays added until you watch it (or drop the show), however long that takes.
        val had = if (before.first == provider) before.second else emptyMap()
        val next = ConcurrentHashMap<Int, Ready>()
        val looked = after.size
        coroutineScope {
            for ((id, seen) in watched) {
                val dates = dates(id)
                val k = known[id]
                // Only shows with something newer out that you haven't watched, or one dated today: no look at the rest's seasons.
                val newer = k != null && k.lastEpisode !in seen && justOut(k.last, today, false, seenAt[id], sameDay = true) ||
                    k != null && daysOut(k.next, today) == 0L
                if (dates.isEmpty() && !newer && id !in had) continue
                launch { gate.withPermit { nextOut(id, seen, dates, today, had[id], seenAt[id])?.let { next[id] = it } } }
            }
        }
        val late = next.count { (id, r) -> (r.season to r.episode) !in dates(id) }
        ready = provider to next
        if (due.isNotEmpty() || asked > 0 || before != ready || after.size != looked) save()
        if (due.isNotEmpty() || asked > 0) AppLog.i("early", "${watched.size} shows · ${due.size} asked on TMDb · ${soon.size} with an episode due soon · " +
            "$asked asked on TVmaze · your next episode is out early in ${next.size - late}, just out in $late (${System.currentTimeMillis() - started} ms)")
        (next - before.second.keys).forEach { (id, r) ->
            AppLog.i("early", "show $id S${r.season}E${r.episode} is your next episode (${if ((r.season to r.episode) in dates(id)) "out early" else "just out"}): in Next Episode if ${provider} doesn't list it")
        }
        if (changed.isNotEmpty() || (before.second != next && (before.first == provider || next.isNotEmpty()))) tell(changed)
    }

    /** For a show page: checks this one show now if it's due. True when its dates changed. */
    suspend fun ensure(tmdbId: Int): Boolean = withContext(Dispatchers.IO) {
        try {
            if (tmdbDue(tmdbId)) askTmdb(tmdbId)
            if (!soon(tmdbId) || !mazeDue(tmdbId)) return@withContext false
            val changed = askMaze(tmdbId)
            save()
            if (changed) tell(setOf(tmdbId))
            changed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun tell(shows: Set<Int>) = withContext(Dispatchers.Main) { runCatching { onChange?.invoke(shows) }; Unit }

    private fun tmdbDue(id: Int): Boolean {
        val k = known[id] ?: return true
        return System.currentTimeMillis() - k.tmdbAt > if (k.ended) ENDED_EVERY else TMDB_EVERY
    }

    private suspend fun askTmdb(id: Int) {
        val a = runCatching { tmdb.airing(id) }.getOrNull() ?: return
        known[id] = Known(System.currentTimeMillis(), a.next?.airDate.orEmpty(), a.next?.season ?: 0, a.ended, known[id]?.mazeAt ?: 0L,
            a.last?.airDate.orEmpty(), a.last?.let { "${it.season}:${it.episode}" }.orEmpty())
    }

    /** TMDb has its next episode in the coming weeks (or had, and an early date was found: until that's past). */
    private fun soon(id: Int): Boolean {
        val k = known[id] ?: return false
        if (k.season <= 0) return false
        val date = runCatching { LocalDate.parse(k.next) }.getOrNull() ?: return false
        val today = LocalDate.now()
        return date.isAfter(today) && !date.isAfter(today.plusDays(SOON_DAYS))
    }

    private fun mazeDue(id: Int) = System.currentTimeMillis() - (known[id]?.mazeAt ?: 0L) > MAZE_EVERY

    /** Asks TVmaze about the show's coming season. True when what's out early changed. */
    private suspend fun askMaze(id: Int): Boolean {
        val k = known[id] ?: return false
        val maze = TvMaze.episodes(tmdb, id)
        // Couldn't be asked: tried again in a while.
        known[id] = k.copy(mazeAt = System.currentTimeMillis() - if (maze == null) MAZE_EVERY - RETRY else 0L)
        if (maze == null) return false
        val ours = (listOf(k.season - 1, k.season).filter { it > 0 }).flatMap { tmdb.seasonAsDated(id, it) }
        val now = outEarly(ours, parse(maze))
        val was = dates(id)
        if (now.isEmpty()) early.remove(id) else early[id] = now
        (now - was.keys).forEach { (ep, o) ->
            AppLog.i("early", "show $id S${ep.first}E${ep.second}: out since ${o.date} on TVmaze${if (o.picture.isBlank()) "" else " (with a picture)"}, TMDb says ${ours.firstOrNull { it.season == ep.first && it.number == ep.second }?.airDate}")
        }
        return now != was
    }

    /** Your next episode of the show, if it's one that's out early or came out since you last watched. [was]: what it was last time. */
    private suspend fun nextOut(id: Int, watched: Set<String>, dates: Map<Pair<Int, Int>, Tmdb.EarlyOut>, today: LocalDate, was: Ready?, seenAt: Long?): Ready? {
        val last = watched.mapNotNull { w -> w.split(":").mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 && it[0] > 0 }?.let { it[0] to it[1] } }
            .maxWithOrNull(compareBy({ it.first }, { it.second })) ?: return null
        val k = known[id]
        val from = "${last.first}:${last.second}|${k?.lastEpisode}|${k?.next}"
        val next = after[id]?.takeIf { it.from == from }
            ?: NextUp.following(listOf(last.first, last.first + 1), { n -> tmdb.season(id, n) }, last.first, last.second)
                ?.let { After(from, it.season, it.number, it.airDate) }?.also { after[id] = it }
            ?: return null
        val r = Ready(next.season, next.number)
        if ((next.season to next.number) in dates || justOut(next.date, today, r == was, seenAt)) return r
        // Dated today: out once TVmaze's time for it has come. It isn't known there: tomorrow.
        if (daysOut(next.date, today) != 0L) return null
        val maze = TvMaze.episodes(tmdb, id) ?: return null
        return r.takeIf { onToday(parse(maze), next.season, next.number, System.currentTimeMillis(), today) }
    }

    private fun load() {
        runCatching {
            val o = JSONObject(file.takeIf { it.exists() }?.readText() ?: return)
            val sameRules = o.optInt("rules") == RULES
            o.optJSONObject("known")?.let { k ->
                k.keys().forEach { id ->
                    val a = k.getJSONArray(id)
                    // Saved by an earlier version, without the newest episode: asked again.
                    known[id.toInt()] = Known(if (a.length() < 7) 0L else a.getLong(0), a.getString(1), a.getInt(2), a.getBoolean(3), if (sameRules) a.getLong(4) else 0L, a.optString(5), a.optString(6))
                }
            }
            o.optJSONObject("early")?.let { m ->
                m.keys().forEach { id ->
                    val eps = m.getJSONObject(id)
                    early[id.toInt()] = eps.keys().asSequence().associate { e -> e.split(":").let { it[0].toInt() to it[1].toInt() } to
                        (eps.optJSONArray(e)?.let { Tmdb.EarlyOut(it.getString(0), it.optString(1)) } ?: Tmdb.EarlyOut(eps.getString(e))) }
                }
            }
            o.optJSONObject("after")?.let { m ->
                m.keys().forEach { id -> m.getJSONArray(id).let { after[id.toInt()] = After(it.getString(0), it.getInt(1), it.getInt(2), it.getString(3)) } }
            }
            o.optJSONObject("ready")?.let { m ->
                ready = o.optString("provider") to m.keys().asSequence().associate { id -> id.toInt() to m.getJSONArray(id).let { Ready(it.getInt(0), it.getInt(1)) } }
            }
        }
    }

    @Synchronized private fun save() {
        runCatching {
            val k = JSONObject()
            known.forEach { (id, v) -> k.put("$id", JSONArray().put(v.tmdbAt).put(v.next).put(v.season).put(v.ended).put(v.mazeAt).put(v.last).put(v.lastEpisode)) }
            val m = JSONObject()
            early.forEach { (id, eps) -> m.put("$id", JSONObject().also { o -> eps.forEach { (e, d) -> o.put("${e.first}:${e.second}", JSONArray().put(d.date).put(d.picture)) } }) }
            val n = JSONObject()
            after.forEach { (id, a) -> n.put("$id", JSONArray().put(a.from).put(a.season).put(a.number).put(a.date)) }
            val r = JSONObject()
            ready.second.forEach { (id, e) -> r.put("$id", JSONArray().put(e.season).put(e.episode)) }
            file.writeText(JSONObject().put("rules", RULES).put("known", k).put("early", m).put("provider", ready.first).put("ready", r).put("after", n).toString())
        }
    }

    /** One of TVmaze's episodes. [at]: the exact time, when it has one. */
    data class MazeEpisode(val season: Int, val number: Int, val name: String, val date: String, val at: Long?, val picture: String = "")

    companion object {
        private const val HOUR = 3_600_000L
        private const val TMDB_EVERY = 12 * HOUR
        private const val ENDED_EVERY = 14 * 24 * HOUR
        private const val MAZE_EVERY = 8 * HOUR
        private const val RETRY = HOUR / 2
        /** How far ahead (TMDb's date) an episode is looked into, and the most the two dates may differ. */
        private const val SOON_DAYS = 30L
        /** The most they may differ when it's the same title on both: a season that streamed in the fall and is on the TV channel after Christmas. */
        private const val FAR_DAYS = 183L
        /** Goes up when what counts as out early changes, so shows are looked at again right away. */
        private const val RULES = 2
        /** How long after its date an episode counts as one that came out lately. */
        private const val LATELY_DAYS = 30L

        /** Days since [date], negative when it's still to come, null without one. */
        private fun daysOut(date: String, today: LocalDate): Long? =
            runCatching { ChronoUnit.DAYS.between(LocalDate.parse(date.take(10)), today) }.getOrNull()

        /**
         * Whether an episode dated [date] is out and new to you: it came out after you last watched the show
         * ([seenAt]), or up to 30 days before (catching up, or marking the season after the new one had started).
         * Going by that and not by today, every device comes to the same answer, whenever it's opened. When the
         * last time isn't known: in the last 30 days. Not on the day itself unless [sameDay], when it may only be
         * on tonight (see [onToday]). One that was [already] out stays so.
         */
        fun justOut(date: String, today: LocalDate, already: Boolean, seenAt: Long? = null, sameDay: Boolean = false): Boolean {
            val days = daysOut(date, today) ?: return false
            if (already) return days >= 0
            if (days < (if (sameDay) 0 else 1)) return false
            if (seenAt == null || seenAt <= 0) return days <= LATELY_DAYS
            val seen = java.time.Instant.ofEpochMilli(seenAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            return (daysOut(date, seen) ?: return false) <= LATELY_DAYS
        }

        /** Whether TVmaze has the episode out by [now]: its exact time has come, or it has only a date (a streaming release), today's or before. */
        fun onToday(maze: List<MazeEpisode>, season: Int, number: Int, now: Long, today: LocalDate): Boolean {
            val m = maze.firstOrNull { it.season == season && it.number == number } ?: return false
            return if (m.at != null) m.at <= now else (daysOut(m.date, today) ?: return false) >= 0
        }

        fun parse(episodes: JSONArray): List<MazeEpisode> = (0 until episodes.length()).mapNotNull { i ->
            val e = episodes.optJSONObject(i) ?: return@mapNotNull null
            if (e.optString("type").endsWith("_special")) return@mapNotNull null
            val season = e.optInt("season", -1).takeIf { it > 0 } ?: return@mapNotNull null
            val number = if (e.isNull("number")) return@mapNotNull null else e.optInt("number", -1).takeIf { it > 0 } ?: return@mapNotNull null
            val timed = !e.isNull("airtime") && e.optString("airtime").isNotBlank()
            val at = if (timed) runCatching { java.time.OffsetDateTime.parse(e.optString("airstamp")).toInstant().toEpochMilli() }.getOrNull() else null
            MazeEpisode(season, number, if (e.isNull("name")) "" else e.optString("name"), if (e.isNull("airdate")) "" else e.optString("airdate"), at,
                e.optJSONObject("image")?.let { i -> if (i.isNull("original")) "" else i.optString("original") }.orEmpty())
        }

        private fun plain(name: String) = name.lowercase().replace("&", "and").filter { it.isLetterOrDigit() }
        /** "TBA", "Episode 4": a placeholder, or a name that proves nothing. */
        private fun placeholder(name: String) = plain(name).let { it.isBlank() || it == "tba" || it == "tbd" }
        private fun generic(name: String) = placeholder(name) || Regex("(episode|chapter|part)\\d+").matches(plain(name))

        /** The same episode by name ("Salem Coven: Witch City" is "Witch City"). */
        fun sameName(a: String, b: String): Boolean {
            if (generic(a) || generic(b)) return false
            val x = plain(a); val y = plain(b)
            if (x == y) return true
            val short = if (x.length < y.length) x else y
            return short.length >= 5 && (x.endsWith(y) || y.endsWith(x) || x.startsWith(y) || y.startsWith(x))
        }

        /**
         * Which of [ours] (TMDb's, with its own dates) are out by TVmaze's earlier date. The two sometimes number
         * episodes differently, and TVmaze fills coming weeks in with guessed dates, so an episode counts only when
         * TVmaze has a real name for it, and it's the same one by name, or the one before it lines up on both.
         */
        fun outEarly(ours: List<Episode>, maze: List<MazeEpisode>, now: Long = System.currentTimeMillis(), today: LocalDate = LocalDate.now()): Map<Pair<Int, Int>, Tmdb.EarlyOut> {
            val theirs = maze.associateBy { it.season to it.number }
            fun day(s: String) = runCatching { LocalDate.parse(s.take(10)) }.getOrNull()
            val inOrder = ours.filter { it.season > 0 }.sortedWith(compareBy({ it.season }, { it.number }))
            fun linesUp(before: Episode?): Boolean {
                val m = theirs[(before ?: return false).season to before.number] ?: return false
                // The last of a season has to be the last on both.
                if (inOrder.none { it.season == before.season && it.number > before.number } && maze.any { it.season == before.season && it.number > before.number }) return false
                if (sameName(before.name, m.name)) return true
                val a = day(before.airDate) ?: return false
                val b = day(m.date) ?: return false
                return kotlin.math.abs(ChronoUnit.DAYS.between(a, b)) <= 1
            }
            val out = LinkedHashMap<Pair<Int, Int>, Tmdb.EarlyOut>()
            inOrder.forEachIndexed { i, ep ->
                val date = day(ep.airDate) ?: return@forEachIndexed
                if (!date.isAfter(today)) return@forEachIndexed
                val m = theirs[ep.season to ep.number] ?: return@forEachIndexed
                val sooner = day(m.date) ?: return@forEachIndexed
                val apart = ChronoUnit.DAYS.between(sooner, date)
                if (apart <= 0 || apart > (if (!generic(ep.name) && plain(ep.name) == plain(m.name)) FAR_DAYS else SOON_DAYS)) return@forEachIndexed
                if (if (m.at != null) m.at > now else sooner.isAfter(today)) return@forEachIndexed
                if (placeholder(m.name)) return@forEachIndexed
                if (sameName(ep.name, m.name) || linesUp(inOrder.getOrNull(i - 1))) out[ep.season to ep.number] = Tmdb.EarlyOut(m.date.take(10), m.picture)
            }
            return out
        }
    }
}
