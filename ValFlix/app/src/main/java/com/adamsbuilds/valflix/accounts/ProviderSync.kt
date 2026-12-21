package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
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

    fun check(trackers: List<WatchTracker>) {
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
                val m = episodes.getOrPut(show) { HashMap() }
                eps.forEach { (k, at) -> m[k] = maxOf(m[k] ?: 0L, at) }
            }
        }
        // Each title's newest resume point (by when it was set; when no service says, the furthest along),
        // unless the title is watched on any of them, or it's more than a month old.
        val cutoff = System.currentTimeMillis() - RESUME_DAYS * 24 * 3600_000L
        val resume = HashMap<String, Pair<Float, Long>>()
        ok.values.forEach { d ->
            d.resume.forEach { (k, v) ->
                val cur = resume[k]
                if (cur == null || v.second > cur.second || (v.second == cur.second && v.first > cur.first)) resume[k] = v
            }
        }
        val resumeWinners = resume.filter { (k, v) ->
            v.first in 2f..79f && (v.second == 0L || v.second >= cutoff) && !watchedIn(k, movies, episodes)
        }

        val targets = trackers.map { t ->
            val d = ok[t] ?: return@map Target(t, emptyMap(), emptyMap(), emptyMap(), 0, "Couldn't read it right now")
            val addMovies = movies.filterKeys { it !in d.movies }
            val addEpisodes = episodes.mapNotNull { (show, eps) ->
                val have = d.episodes[show].orEmpty()
                eps.filterKeys { it !in have }.takeIf { it.isNotEmpty() }?.let { show to it }
            }.toMap()
            val addResume = resumeWinners.filter { (k, v) ->
                val mine = d.resume[k]
                mine == null || kotlin.math.abs(mine.first - v.first) > 1f
            }.mapValues { it.value.first }
            val requests = t.syncRequests(addMovies.size, addEpisodes) + addResume.size * t.resumeRequests
            val left = RateGuard.leftToday(t.name)
            val problem = if (left != null && requests > 0 && requests > left - 25)
                "Needs about $requests requests and ${t.name} has $left left today. Try again after it resets." else null
            Target(t, addMovies, addEpisodes, addResume, requests, problem)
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
            val lines = mutableListOf<String>()
            for (tg in plan.targets) {
                val t = tg.tracker
                if (tg.problem != null) { lines += "${t.name}: left out (${tg.problem})"; continue }
                if (tg.nothing) { lines += "${t.name}: already in sync"; continue }
                val total = tg.movies.size + tg.episodeCount
                var ok = true
                if (total > 0) {
                    _state.value = State.Running("${t.name}: adding ${describe(tg.movies.size, tg.episodeCount)}…")
                    ok = runCatching {
                        t.syncAdd(tg.movies, tg.episodes) { n -> _state.value = State.Running("${t.name}: added $n of $total…") }
                    }.getOrElse { AppLog.w("sync", "${t.name}: ${it.javaClass.simpleName} ${it.message.orEmpty().take(120)}"); false }
                }
                var resumed = 0
                if (ok && tg.resume.isNotEmpty()) {
                    _state.value = State.Running("${t.name}: setting ${tg.resume.size} resume point${if (tg.resume.size == 1) "" else "s"}…")
                    tg.resume.forEach { (k, pct) ->
                        val e = eventOf(k, pct) ?: return@forEach
                        if (runCatching { t.scrobble(e) }.getOrDefault(false)) resumed++
                    }
                }
                lines += if (!ok) "${t.name}: didn't take it. Nothing else was changed there; try again later."
                else "${t.name}: added ${describe(tg.movies.size, tg.episodeCount)}" +
                    (if (tg.resume.isNotEmpty()) ", $resumed of ${tg.resume.size} resume point${if (tg.resume.size == 1) "" else "s"}" else "")
            }
            lines.forEach { AppLog.i("sync", it) }
            _state.value = State.Done(lines)
        }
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
