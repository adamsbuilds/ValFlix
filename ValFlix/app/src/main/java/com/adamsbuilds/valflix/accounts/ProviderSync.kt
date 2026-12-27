package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.Tmdb
import com.adamsbuilds.valflix.core.RateGuard
import com.adamsbuilds.valflix.tmdb.MediaType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Sync watch providers (Settings › Accounts): makes the linked accounts you pick agree on what's
 * watched and where you stopped. Only adds, never removes: watched on any of them means watched on all
 * (with the time it was watched, where the service says), and each title's newest resume point goes to
 * the others, unless it's been watched since. Watchlists and lists are left alone (each service keeps
 * them its own way).
 *
 * Two steps: [check] reads every account and works out what each would get (shown before anything is
 * written), then [run] writes it. The run carries on in the background if the window is closed, so it
 * can't be stopped halfway by accident.
 */
object ProviderSync {
    /** What one account would get. [problem]: why it's left out (couldn't be read, not enough of today's allowance). */
    class Target(
        val tracker: WatchTracker,
        val movies: Map<Int, Long>,
        val episodes: Map<Int, Map<String, Long>>,
        val resume: Map<String, Float>,
        val requests: Int,
        val problem: String?,
        /** Shows left alone because this account numbers them differently. */
        val skippedShows: Int = 0,
        /** Movies and episodes left out because this account was sent them before and didn't keep them. */
        val refused: Int = 0,
    ) {
        val episodeCount get() = episodes.values.sumOf { it.size }
        val nothing get() = movies.isEmpty() && episodes.isEmpty() && resume.isEmpty()
    }

    class Plan(val targets: List<Target>, val at: Long = System.currentTimeMillis())

    sealed interface State {
        data object Idle : State
        data class Checking(val step: String) : State
        data class Ready(val plan: Plan) : State
        data class Running(val step: String) : State
        data class Done(val lines: List<String>) : State
        data class Failed(val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    /** Not tied to the window: a sync once started finishes even if it's closed. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val busy get() = _state.value is State.Checking || _state.value is State.Running

    /** Resume points older than this aren't copied (a half-watched film from years ago shouldn't come back everywhere). */
    private const val RESUME_DAYS = 30L

    fun reset() { if (!busy) _state.value = State.Idle }

    @Volatile private var prefs: Prefs? = null
    @Volatile private var tmdb: Tmdb? = null

    /**
     * What each account was sent before and still didn't have after the sync (it said yes but didn't keep it:
     * an episode it doesn't know, a show it files its own way). Not offered to that account again for
     * [REFUSED_DAYS] days, so a check that says "already in sync" means it. Kept as "m:<tmdb>" or
     * "e:<show>:<season>:<episode>", each with when it was found.
     */
    private const val REFUSED_DAYS = 60L
    private fun refusedKey(t: WatchTracker) = "sync.refused.${t.id}"

    private fun refused(t: WatchTracker): Set<String> {
        val p = prefs ?: return emptySet()
        // Turned down before ValFlix knew these are part of one show on Simkl: worth offering again, once.
        if (t.id == "simkl" && !p.bool("sync.split_retry", false)) {
            val ids = SplitShows.builtIn.values.flatMap { it.tmdbIds }.toSet()
            val kept = p.str(refusedKey(t)).split('\n').filter { l -> !(l.startsWith("e:") && l.split(':').getOrNull(1)?.toIntOrNull() in ids) }
            p.set(refusedKey(t), kept.joinToString("\n"))
            p.set("sync.split_retry", true)
        }
        val cutoff = System.currentTimeMillis() - REFUSED_DAYS * 24 * 3600_000L
        return p.str(refusedKey(t)).split('\n').mapNotNull { line ->
            val (k, at) = line.split('@').takeIf { it.size == 2 } ?: return@mapNotNull null
            k.takeIf { (at.toLongOrNull() ?: 0L) >= cutoff }
        }.toSet()
    }

    private fun addRefused(t: WatchTracker, keys: Collection<String>) {
        val p = prefs ?: return
        if (keys.isEmpty()) return
        val now = System.currentTimeMillis()
        val cutoff = now - REFUSED_DAYS * 24 * 3600_000L
        val kept = p.str(refusedKey(t)).split('\n').filter { line ->
            val parts = line.split('@')
            parts.size == 2 && (parts[1].toLongOrNull() ?: 0L) >= cutoff && parts[0] !in keys
        }
        p.set(refusedKey(t), (kept + keys.map { "$it@$now" }).joinToString("\n"))
    }

    fun check(trackers: List<WatchTracker>, prefs: Prefs, tmdb: Tmdb) {
        this.prefs = prefs; this.tmdb = tmdb
        if (busy) return
        _state.value = State.Checking("Reading ${trackers.firstOrNull()?.name ?: ""}…")
        scope.launch {
            _state.value = runCatching { State.Ready(plan(trackers)) }.getOrElse {
                AppLog.w("sync", "check failed: ${it.javaClass.simpleName} ${it.message.orEmpty().take(120)}")
                State.Failed("Something went wrong while reading your accounts. Try again in a moment.")
            }
        }
    }

    private suspend fun plan(trackers: List<WatchTracker>): Plan {
        val read = LinkedHashMap<WatchTracker, SyncData?>()
        // What's on each account now, not what was read a few minutes ago.
        trackers.forEach { runCatching { it.freshen() } }
        for (t in trackers) {
            _state.value = State.Checking("Reading ${t.name}…")
            read[t] = runCatching { t.syncRead() }.getOrNull()
        }
        val ok = read.filterValues { it != null }.mapValues { it.value!! }

        // Everything watched on any of them, each with its newest known time.
        val movies = HashMap<Int, Long>()
        val episodes = HashMap<Int, HashMap<String, Long>>()
        ok.values.forEach { d ->
            d.movies.forEach { (id, at) -> movies[id] = maxOf(movies[id] ?: 0L, at) }
            d.episodes.forEach { (show, eps) ->
                if (show in d.noCopy) return@forEach
                val m = episodes.getOrPut(show) { HashMap() }
                eps.forEach { (k, at) -> m[k] = maxOf(m[k] ?: 0L, at) }
            }
        }
        // Each title's furthest resume point from the last month, unless the title is watched on any of them.
        // Furthest, not newest: a resume point a sync copied gets that moment as its time on the service it
        // went to, so "newest" could be an older, lower one coming back and pulling a nearly finished episode
        // back to where it was earlier. One past 79% (nearly done) isn't copied, and nothing lower is copied
        // over it either.
        val cutoff = System.currentTimeMillis() - RESUME_DAYS * 24 * 3600_000L
        val resume = HashMap<String, Pair<Float, Long>>()
        ok.values.forEach { d ->
            d.resume.forEach { (k, v) ->
                if (v.second != 0L && v.second < cutoff) return@forEach
                val cur = resume[k]
                if (cur == null || v.first > cur.first) resume[k] = v
            }
        }
        val resumeWinners = resume.filter { (k, v) -> v.first in 2f..79f && !watchedIn(k, movies, episodes) }

        ok.forEach { (t, d) ->
            AppLog.i("sync", "${t.name} has ${d.movies.size} movies, ${d.episodes.size} shows, ${d.episodes.values.sumOf { it.size }} episodes, ${d.resume.size} resume points")
        }
        val targets = trackers.map { t ->
            val d = ok[t] ?: return@map Target(t, emptyMap(), emptyMap(), emptyMap(), 0, "Couldn't read it right now")
            val no = refused(t)
            var refusedHere = 0
            val addMovies = movies.filterKeys { it !in d.movies }.filterKeys { id -> ("m:$id" !in no).also { if (!it) refusedHere++ } }
            // Episodes, show by show, from the one other account with the most of that show watched (not
            // everyone's put together: services number some shows differently, anime and long-running ones
            // especially, so the same episodes can look like different ones). Only when that account has more
            // watched than this one, and when what this one has matches it (80% of its episodes the same):
            // otherwise the show is numbered differently here and left alone, so no wrong episode gets marked.
            val addEpisodes = HashMap<Int, Map<String, Long>>()
            val why = mutableListOf<String>()
            var skipped = 0
            episodes.keys.forEach { show ->
                // A show this account files its own way (Simkl's anime, numbered by AniDB rather than TMDb's
                // seasons) is left to it: episodes sent in TMDb numbering never line up, so the same ones would
                // be offered on every check.
                if (show in d.noCopy) {
                    if (d.episodes[show].orEmpty().size < (ok.filterKeys { it !== t }.values.maxOfOrNull { it.episodes[show]?.size ?: 0 } ?: 0))
                        why += "show $show: skipped, ${t.name} keeps its own numbering for it"
                    return@forEach
                }
                val have = d.episodes[show].orEmpty()
                val (from, best) = ok.filterKeys { it !== t }.mapNotNull { (o, od) -> od.episodes[show]?.takeIf { show !in od.noCopy }?.let { o to it } }
                    .maxByOrNull { it.second.size } ?: return@forEach
                if (best.size <= have.size) return@forEach
                // A film filed as an episode somewhere (PunchPlay files some anime films as "episode 1"): its id
                // is a film's, and as a show id it's some other show entirely (Spirited Away, film 129, came out
                // as the show Soccer Aid). A one- or two-episode "show" whose id is also a watched film is left out.
                if (have.isEmpty() && best.size <= 2 && show in movies) {
                    why += "show $show: skipped, looks like the film with the same id filed as an episode (from ${from.name})"
                    return@forEach
                }
                val common = have.keys.count { it in best }
                if (have.isNotEmpty() && common < have.size * 0.8) {
                    skipped++
                    why += "show $show: skipped, numbered differently (has ${have.size}, ${from.name} has ${best.size}, $common the same)"
                    return@forEach
                }
                val add = best.filterKeys { it !in have }.filterKeys { k -> ("e:$show:$k" !in no).also { if (!it) refusedHere++ } }
                if (add.isNotEmpty()) {
                    addEpisodes[show] = add
                    why += "show $show: +${add.size} from ${from.name} (has ${have.size}, ${from.name} has ${best.size})"
                }
            }
            // The shows behind the number (TMDb ids, the biggest first), for the log.
            why.sortedByDescending { line -> Regex("\\+(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }.take(15)
                .forEach { AppLog.i("sync", "${t.name} · $it") }
            if (skipped > 15) AppLog.i("sync", "${t.name} · $skipped shows skipped in all (numbered differently)")
            if (refusedHere > 0) AppLog.i("sync", "${t.name} · $refusedHere left out: sent before and not kept")
            // Only forward: an account's own resume point is never moved back to an earlier spot.
            val addResume = resumeWinners.filter { (k, v) ->
                val mine = d.resume[k]
                mine == null || v.first - mine.first > 1f
            }.filter { (k, v) -> (resumeKey(k, v.first) !in no).also { if (!it) refusedHere++ } }.mapValues { it.value.first }
            val requests = t.syncRequests(addMovies.size, addEpisodes) + addResume.size * t.resumeRequests
            val left = RateGuard.leftToday(t.name)
            val problem = if (left != null && requests > 0 && requests > left - 25)
                "Needs about $requests requests and ${t.name} has $left left today. Try again after it resets." else null
            Target(t, addMovies, addEpisodes, addResume, requests, problem, skipped, refusedHere)
        }
        targets.forEach { tg ->
            AppLog.i("sync", "${tg.tracker.name}: would add ${tg.movies.size} movies, ${tg.episodeCount} episodes, ${tg.resume.size} resume points " +
                "(~${tg.requests} requests)" + (tg.problem?.let { " · left out: $it" } ?: ""))
        }
        return Plan(targets)
    }

    private fun watchedIn(key: String, movies: Map<Int, Long>, episodes: Map<Int, Map<String, Long>>): Boolean {
        val p = key.split(":")
        return when (p.firstOrNull()) {
            "m" -> p.getOrNull(1)?.toIntOrNull()?.let { it in movies } == true
            "e" -> p.getOrNull(1)?.toIntOrNull()?.let { show -> episodes[show]?.containsKey("${p.getOrNull(2)}:${p.getOrNull(3)}") } == true
            else -> false
        }
    }

    /** Writes [plan] (only the accounts with something to add and no problem). */
    fun run(plan: Plan) {
        if (busy) return
        _state.value = State.Running("Starting…")
        scope.launch {
            // No "busy, showing saved data" pop-ups from a service that's only being written to here.
            RateGuard.quiet = true
            try { runPlan(plan) } finally { RateGuard.quiet = false }
        }
    }

    private suspend fun runPlan(plan: Plan) {
        kotlin.run {
            val lines = mutableListOf<String>()
            val resumeTried = HashSet<WatchTracker>()
            for (tg in plan.targets) {
                val t = tg.tracker
                if (tg.problem != null) { lines += "${t.name}: left out (${tg.problem})"; continue }
                if (tg.nothing) { lines += "${t.name}: already in sync"; continue }
                val total = tg.movies.size + tg.episodeCount
                var ok = true
                var went = 0
                if (total > 0) {
                    _state.value = State.Running("${t.name}: adding ${describe(tg.movies.size, tg.episodeCount)}…")
                    ok = runCatching {
                        t.syncAdd(tg.movies, tg.episodes) { n -> went = n; _state.value = State.Running("${t.name}: added $n of $total…") }
                    }.getOrElse { AppLog.w("sync", "${t.name}: ${it.javaClass.simpleName} ${it.message.orEmpty().take(120)}"); false }
                }
                var resumed = 0
                // Resume points go too when most of the history went in (one title it didn't know isn't a reason to skip them).
                if ((ok || went > 0) && tg.resume.isNotEmpty()) {
                    resumeTried += t
                    _state.value = State.Running("${t.name}: setting ${tg.resume.size} resume point${if (tg.resume.size == 1) "" else "s"}…")
                    tg.resume.forEach { (k, pct) ->
                        val e = eventOf(k, pct) ?: return@forEach
                        if (runCatching { t.scrobble(e) }.getOrDefault(false)) resumed++
                    }
                }
                lines += if (!ok && went > 0 && total - went <= 5) "${t.name}: added $went of $total (it didn't know the rest)" +
                    (if (tg.resume.isNotEmpty()) ", $resumed of ${tg.resume.size} resume point${if (tg.resume.size == 1) "" else "s"}" else "")
                else if (!ok && went > 0) "${t.name}: didn't finish ($went of $total went in). Check again and sync to add the rest."
                else if (!ok) "${t.name}: didn't take it. Nothing was changed there; try again later."
                else "${t.name}: added ${describe(tg.movies.size, tg.episodeCount)}" +
                    (if (tg.resume.isNotEmpty()) ", $resumed of ${tg.resume.size} resume point${if (tg.resume.size == 1) "" else "s"}" else "")
            }
            // What each account still doesn't have afterwards: logged by name, and not offered to it again.
            val sent = plan.targets.filter { it.problem == null && !it.nothing }
            if (sent.isNotEmpty()) {
                _state.value = State.Running("Checking what each account kept…")
                kotlinx.coroutines.delay(5_000)
                for (tg in sent) {
                    val t = tg.tracker
                    runCatching { t.freshen() }
                    val now = runCatching { t.syncRead() }.getOrNull() ?: continue
                    val missing = tg.movies.keys.filter { it !in now.movies }.map { "m:$it" } +
                        tg.episodes.flatMap { (show, eps) -> eps.keys.filter { k -> now.episodes[show]?.containsKey(k) != true }.map { "e:$show:$it" } } +
                        // A resume point it said yes to but doesn't show (or shows somewhere else): remembered with its
                        // percentage, so a newer one for the same title is still offered.
                        tg.resume.takeIf { t in resumeTried }.orEmpty()
                            .filter { (k, pct) -> now.resume[k]?.let { kotlin.math.abs(it.first - pct) > 1f } ?: true }
                            .map { (k, pct) -> resumeKey(k, pct) }
                    if (missing.isEmpty()) continue
                    // A whole batch missing is more likely a slow or failed read than refusals: not remembered.
                    val total = tg.movies.size + tg.episodeCount
                    if (missing.size > 20 && missing.size * 2 > total) {
                        AppLog.w("sync", "${t.name}: ${missing.size} of $total not there yet after the sync (not remembered as refused)")
                        continue
                    }
                    addRefused(t, missing)
                    val names = missing.take(30).map { k -> nameOf(k) }
                    AppLog.i("sync", "${t.name} didn't keep ${missing.size} (left out of later checks): " + names.joinToString("; ") +
                        if (missing.size > 30) "; …" else "")
                    lines += "${t.name}: didn't keep ${missing.size} (they won't be offered to it again)"
                }
            }
            lines.forEach { AppLog.i("sync", it) }
            _state.value = State.Done(lines)
        }
    }

    private fun resumeKey(key: String, pct: Float) = "r:$key:${pct.toInt()}"

    /** "Title (movie 123)" or "Show S1E4 (show 456)", for the log. */
    private suspend fun nameOf(key: String): String {
        if (key.startsWith("r:")) {
            val inner = key.removePrefix("r:").substringBeforeLast(':')
            return nameOf(inner) + " resume point at ${key.substringAfterLast(':')}%"
        }
        val p = key.split(":")
        val id = p.getOrNull(1)?.toIntOrNull() ?: return key
        val movie = p[0] == "m"
        val title = runCatching { tmdb?.basic(if (movie) MediaType.MOVIE else MediaType.TV, id)?.title }.getOrNull()
        return if (movie) "${title ?: "?"} (movie $id)" else "${title ?: "?"} S${p.getOrNull(2)}E${p.getOrNull(3)} (show $id)"
    }

    private fun describe(movies: Int, episodes: Int): String = listOfNotNull(
        movies.takeIf { it > 0 }?.let { "$it movie${if (it == 1) "" else "s"}" },
        episodes.takeIf { it > 0 }?.let { "$it episode${if (it == 1) "" else "s"}" },
    ).joinToString(" and ").ifEmpty { "nothing" }

    private fun eventOf(key: String, pct: Float): WatchEvent? {
        val p = key.split(":")
        return when (p.firstOrNull()) {
            "m" -> p.getOrNull(1)?.toIntOrNull()?.let { WatchEvent(MediaType.MOVIE, it, null, null, pct.toDouble()) }
            "e" -> {
                val show = p.getOrNull(1)?.toIntOrNull() ?: return null
                val s = p.getOrNull(2)?.toIntOrNull() ?: return null
                val e = p.getOrNull(3)?.toIntOrNull() ?: return null
                WatchEvent(MediaType.TV, show, s, e, pct.toDouble())
            }
            else -> null
        }
    }
}
