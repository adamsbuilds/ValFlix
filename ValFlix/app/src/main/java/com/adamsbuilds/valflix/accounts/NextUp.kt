package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.AirMark
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.Episode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The one place that works out where you are in a show: what Play starts, and when there's
 * nothing new to watch, why (next episode's date, caught up, or series finished).
 * The show page, Next Up rows, the long-press menu, quick-play and the player all ask here,
 * so they can't disagree.
 */
object NextUp {
    /** Where you are: part-way through an episode, finished one, or not started. */
    sealed class Position {
        data class Resume(val season: Int, val episode: Int) : Position()
        data class After(val season: Int, val episode: Int) : Position()
        object Start : Position()
    }

    /**
     * What the show page offers.
     * [episode] is what Play starts (null if TMDb has none). [rewatch] means nothing new has aired, so
     * Play goes back to the start. [landOn] is the episode the page opens on. [note] says why there's
     * nothing new.
     */
    data class Plan(
        val episode: Episode?,
        val resume: Boolean,
        val rewatch: Boolean,
        val landOn: Pair<Int, Int>?,
        val note: String?,
    ) {
        val label: String get() = when {
            episode == null -> "Play"
            rewatch -> "Rewatch S${episode.season} E${episode.number}"
            resume -> "Resume S${episode.season} E${episode.number}"
            else -> "Play S${episode.season} E${episode.number}"
        }
    }

    private const val DONE = 0.92

    /**
     * Where you are in a show. ValFlix's own newest progress wins (so a rewatch carries on where
     * you are in it); a finished special doesn't move you, and with nothing played here, the
     * newest episode a linked account has as watched counts.
     */
    fun position(progress: List<Prefs.ProgressEntry>, watched: Set<String>, showId: Int): Position {
        val mine = progress.filter { it.key.startsWith("e:$showId:") }.sortedByDescending { it.updated }.mapNotNull { p ->
            val parts = p.key.split(":")
            val s = parts.getOrNull(2)?.toIntOrNull() ?: return@mapNotNull null
            val e = parts.getOrNull(3)?.toIntOrNull() ?: return@mapNotNull null
            Triple(s, e, p.durationMs > 0 && p.positionMs.toDouble() / p.durationMs > DONE)
        }
        mine.firstOrNull()?.let { (s, e, done) ->
            if (!done) return Position.Resume(s, e)
            if (s > 0) return Position.After(s, e)
        }
        // Nothing played here, or the newest thing was a special: the newest regular episode watched.
        val local = mine.filter { it.third && it.first > 0 }.map { it.first to it.second }
        val account = watched.mapNotNull { k ->
            val parts = k.split(":").map { it.toIntOrNull() ?: 0 }
            val a = parts.getOrNull(0) ?: 0
            if (a > 0) a to (parts.getOrNull(1) ?: 0) else null
        }
        val newest = local.ifEmpty { account }.maxWithOrNull(compareBy({ it.first }, { it.second })) ?: return Position.Start
        return Position.After(newest.first, newest.second)
    }

    /**
     * The episode after S[season] E[episode], aired or not. Specials only lead to more specials;
     * regular seasons carry on into the next season that has episodes.
     */
    suspend fun following(seasons: List<Int>, load: suspend (Int) -> List<Episode>, season: Int, episode: Int): Episode? {
        load(season).filter { it.number > episode }.minByOrNull { it.number }?.let { return it }
        if (season == 0) return null
        for (n in seasons.filter { it > season }.sorted()) load(n).minByOrNull { it.number }?.let { return it }
        return null
    }

    /**
     * Is this episode out? A date says so. With no date, it's out if it's no later than the newest
     * aired episode TMDb names (or, if TMDb names none, we can't tell, so we assume it is).
     */
    fun aired(ep: Episode, lastAired: AirMark?, today: LocalDate = LocalDate.now()): Boolean {
        val date = runCatching { LocalDate.parse(ep.airDate.take(10)) }.getOrNull()
        if (date != null) return !date.isAfter(today)
        if (lastAired == null) return true
        return ep.season < lastAired.season || (ep.season == lastAired.season && ep.number <= lastAired.episode)
    }

    /** The next episode after this one that you can watch now, or null. */
    suspend fun nextAired(d: Details, load: suspend (Int) -> List<Episode>, season: Int, episode: Int, today: LocalDate = LocalDate.now()): Episode? =
        following(regularSeasons(d), load, season, episode)?.takeIf { aired(it, d.lastAired, today) }

    private fun regularSeasons(d: Details): List<Int> = d.seasons.map { it.number }.filter { it > 0 }.distinct().sorted()

    /** The plan for the show page from where you are. */
    suspend fun plan(d: Details, position: Position, load: suspend (Int) -> List<Episode>, today: LocalDate = LocalDate.now()): Plan {
        val seasons = regularSeasons(d)
        suspend fun first(): Episode? {
            for (n in seasons.ifEmpty { listOf(1) }) load(n).minByOrNull { it.number }?.let { return it }
            return null
        }
        return when (position) {
            is Position.Resume -> {
                val ep = load(position.season).firstOrNull { it.number == position.episode }
                if (ep != null) Plan(ep, resume = true, rewatch = false, landOn = position.season to position.episode, note = null)
                else plan(d, Position.After(position.season, position.episode), load, today)
            }
            Position.Start -> {
                val ep = first()
                val note = if (ep != null && !aired(ep, d.lastAired, today)) premiere(ep, today) else null
                Plan(ep, resume = false, rewatch = false, landOn = ep?.let { it.season to it.number }, note = note)
            }
            is Position.After -> {
                val next = following(seasons, load, position.season, position.episode)
                if (next != null && aired(next, d.lastAired, today)) {
                    Plan(next, resume = false, rewatch = false, landOn = next.season to next.number, note = null)
                } else {
                    // Nothing new: Play starts the show again, and the note says why. The page opens where Play
                    // goes (S1 E1), unless an episode is already listed and on its way: then on that one.
                    val start = first()
                    Plan(start, resume = false, rewatch = true,
                        landOn = next?.let { it.season to it.number } ?: start?.let { it.season to it.number } ?: (position.season to position.episode),
                        note = caughtUpNote(next, d, today))
                }
            }
        }
    }

    /** Why there's nothing new: when the next one airs, or that you're caught up / the show has ended. */
    fun caughtUpNote(next: Episode?, d: Details, today: LocalDate = LocalDate.now()): String {
        val nextAiring = d.nextAiring
        val date = next?.airDate?.takeIf { it.isNotBlank() }
            ?: nextAiring?.takeIf { next == null || (it.season == next.season && it.episode == next.number) }?.airDate?.takeIf { it.isNotBlank() }
        val premiere = (next?.number ?: nextAiring?.episode) == 1
        val season = next?.season ?: nextAiring?.season
        when {
            date != null && premiere && season != null -> return "Season $season starts ${friendly(date, today)}"
            date != null -> return "Next episode ${friendly(date, today)}"
            next != null || nextAiring != null -> return "You're caught up"
        }
        return if (d.status in setOf("Ended", "Canceled", "Cancelled")) "Series finished" else "You're caught up"
    }

    private fun premiere(ep: Episode, today: LocalDate): String? {
        val date = ep.airDate.takeIf { it.isNotBlank() } ?: return null
        return "Premieres ${friendly(date, today)}"
    }

    /** "Thu, Dec 4", with the year when it isn't this year. */
    fun friendly(date: String, today: LocalDate = LocalDate.now()): String {
        val day = runCatching { LocalDate.parse(date.take(10)) }.getOrNull() ?: return date
        val pattern = if (day.year == today.year) "EEE, MMM d" else "EEE, MMM d, yyyy"
        return day.format(DateTimeFormatter.ofPattern(pattern, Locale.US))
    }

    // ---- With the app's own data ----

    fun position(graph: AppGraph, showId: Int): Position =
        if (graph.providers.showsLocalProgress) position(graph.prefs.allProgress(), graph.watch.watchedEpisodes(showId), showId)
        else providerPosition(graph.watch.showProgress(showId), graph.watch.watchedEpisodes(showId))

    /**
     * Where you are by the watch provider alone: the furthest episode it holds a resume point for, else the
     * newest regular episode it has as watched.
     */
    fun providerPosition(progress: Map<Pair<Int, Int>, Float>, watched: Set<String>): Position {
        val watchedEps = watched.mapNotNull { k ->
            val p = k.split(":").map { it.toIntOrNull() ?: 0 }
            if (p.size == 2 && p[0] > 0) p[0] to p[1] else null
        }
        val newestWatched = watchedEps.maxWithOrNull(compareBy({ it.first }, { it.second }))
        val resume = progress.filter { (k, v) -> v in 2f..92f && k.first > 0 }.keys
            .filter { newestWatched == null || compareValuesBy(it, newestWatched, { p -> p.first }, { p -> p.second }) > 0 }
            .maxWithOrNull(compareBy({ it.first }, { it.second }))
        if (resume != null) return Position.Resume(resume.first, resume.second)
        return newestWatched?.let { Position.After(it.first, it.second) } ?: Position.Start
    }

    /** The show page's plan, after reading the linked account's watched episodes. */
    suspend fun plan(graph: AppGraph, d: Details): Plan {
        runCatching { graph.watch.loadShow(d.item.id, d.imdbId) }
        return plan(d, position(graph, d.item.id), { n -> graph.tmdb.season(d.item.id, n) })
    }
}
