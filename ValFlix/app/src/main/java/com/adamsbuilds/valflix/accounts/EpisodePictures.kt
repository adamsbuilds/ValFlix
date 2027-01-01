package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.Tmdb
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

/**
 * Pictures from TVmaze for episodes that are out and have none on TMDb (usual the first day or so). TMDb's season
 * answers get them (see [Tmdb.episodePictures]), and TMDb's own picture takes over once it has one.
 */
class EpisodePictures(private val tmdb: Tmdb) {
    private val found = ConcurrentHashMap<Int, Map<Pair<Int, Int>, String>>()

    fun of(show: Int): Map<Pair<Int, Int>, String> = found[show].orEmpty()

    /** Looks for what a season is missing. True when pictures were found that weren't there before. */
    suspend fun look(show: Int, season: Int): Boolean {
        val have = of(show)
        val missing = tmdb.seasonAsDated(show, season).filter { it.stillPath == null && (it.season to it.number) !in have }
        if (missing.none { out(it.airDate) }) return false
        val maze = EarlyAir.parse(TvMaze.episodes(tmdb, show) ?: return false)
        val new = match(missing, maze)
        com.adamsbuilds.valflix.core.AppLog.i("early", "show $show S$season: ${missing.size} episodes without a picture on TMDb, ${new.size} found on TVmaze")
        if (new.isEmpty()) return false
        found.merge(show, new) { a, b -> a + b }
        return true
    }

    companion object {
        private fun day(s: String) = runCatching { LocalDate.parse(s.take(10)) }.getOrNull()
        private fun out(date: String) = day(date)?.let { !it.isAfter(LocalDate.now()) } == true

        /** The same episode: the same number, and the same name or (nearly) the same day, as the two can number them differently. */
        fun match(missing: List<Episode>, maze: List<EarlyAir.MazeEpisode>): Map<Pair<Int, Int>, String> {
            val theirs = maze.associateBy { it.season to it.number }
            return missing.mapNotNull { e ->
                val m = theirs[e.season to e.number]?.takeIf { it.picture.startsWith("http") } ?: return@mapNotNull null
                val a = day(e.airDate); val b = day(m.date)
                val sameDay = a != null && b != null && kotlin.math.abs(ChronoUnit.DAYS.between(a, b)) <= 1
                if (sameDay || EarlyAir.sameName(e.name, m.name)) (e.season to e.number) to m.picture else null
            }.toMap()
        }
    }
}
