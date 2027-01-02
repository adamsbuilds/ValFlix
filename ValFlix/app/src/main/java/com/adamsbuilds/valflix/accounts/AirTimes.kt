package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.tmdb.Tmdb
import java.util.concurrent.ConcurrentHashMap

/**
 * Exact air times for upcoming episodes (TMDb only has dates). TVmaze is asked first: it keeps each
 * episode's real broadcast time. Trakt and Simkl only fill in episodes TVmaze doesn't have (Simkl
 * before Trakt when it's the Main account), so one service's times win and they never disagree on
 * screen. None needs a sign-in. Kept for a day per show (TVmaze asks apps to go easy on it).
 */
class AirTimes(
    private val trakt: Trakt,
    private val simkl: Simkl,
    private val providers: WatchProviders,
    private val tmdb: Tmdb,
) {
    private val cache = ConcurrentHashMap<String, Pair<Long, Map<Pair<Int, Int>, Long>>>()

    /** Times (epoch ms) by (season, episode) for [wanted], as far as the services know them. */
    suspend fun forShow(tmdbId: Int, wanted: Collection<Pair<Int, Int>>): Map<Pair<Int, Int>, Long> {
        val order = listOf(TVMAZE) + if (providers.current.id == simkl.id) listOf(simkl.id, trakt.id) else listOf(trakt.id, simkl.id)
        var times = emptyMap<Pair<Int, Int>, Long>()
        for (source in order) {
            // The earlier service's times stay; the next only adds ones that are missing.
            times = fetch(source, tmdbId) + times
            if (wanted.all { it in times }) break
        }
        return times
    }

    /** TVmaze, found by the show's IMDb or TheTVDB id. Episodes without a set time are left out. */
    private suspend fun tvmaze(tmdbId: Int): Map<Pair<Int, Int>, Long>? {
        val episodes = TvMaze.episodes(tmdb, tmdbId) ?: return null
        val times = parseTvmaze(episodes)
        // Only a date for one that's still to come: a TV channel may have it with a time.
        if (!missesTime(episodes, java.time.LocalDate.now())) return times
        val more = TvMaze.onTv(tmdbId)?.map { onTvTimes(it) }.orEmpty()
        val found = more.asReversed().fold(emptyMap<Pair<Int, Int>, Long>()) { all, list -> all + list } - times.keys
        if (found.isNotEmpty()) AppLog.i("airtimes", "show $tmdbId: ${found.size} more with a time on TVmaze, as a TV channel airs them")
        return times + found
    }

    private suspend fun fetch(source: String, tmdbId: Int): Map<Pair<Int, Int>, Long> {
        val key = "$source:$tmdbId"
        val now = System.currentTimeMillis()
        cache[key]?.let { (at, times) -> if (now - at < TTL) return times }
        val times = try {
            when (source) {
                TVMAZE -> tvmaze(tmdbId)
                simkl.id -> simkl.airTimes(tmdbId)
                else -> trakt.airTimes(tmdbId)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val next = times?.entries?.filter { it.value > now }?.minByOrNull { it.value }
        AppLog.i("airtimes", "show $tmdbId: ${times?.size ?: "no"} episode times from $source" +
            (next?.let { " · next S${it.key.first}E${it.key.second} ${java.time.Instant.ofEpochMilli(it.value)}" } ?: ""))
        // A failed lookup is tried again sooner than a good one.
        cache[key] = (if (times == null) now - TTL + RETRY else now) to (times ?: emptyMap())
        return times ?: emptyMap()
    }

    companion object {
        private const val TTL = 24 * 60 * 60_000L
        private const val RETRY = 10 * 60_000L
        private const val TVMAZE = "tvmaze"

        /** TVmaze episodes: "airstamp" is the exact time; with no "airtime" it's only a placeholder (noon UTC). */
        fun parseTvmaze(episodes: org.json.JSONArray): Map<Pair<Int, Int>, Long> {
            val out = HashMap<Pair<Int, Int>, Long>()
            for (i in 0 until episodes.length()) {
                val e = episodes.optJSONObject(i) ?: continue
                if (e.optString("type") == "significant_special" || e.optString("type") == "insignificant_special") continue
                val season = e.optInt("season", -1).takeIf { it > 0 } ?: continue
                val number = e.optInt("number", -1).takeIf { it > 0 } ?: continue
                if (e.optString("airtime").isBlank() || e.isNull("airtime")) continue
                val stamp = e.optString("airstamp").takeIf { it.isNotBlank() && it != "null" } ?: continue
                runCatching { java.time.OffsetDateTime.parse(stamp).toInstant().toEpochMilli() }.getOrNull()?.let { out[season to number] = it }
            }
            return out
        }

        /** An episode from [today] on that TVmaze has a date for and no time. */
        fun missesTime(episodes: org.json.JSONArray, today: java.time.LocalDate): Boolean = (0 until episodes.length()).any { i ->
            val e = episodes.optJSONObject(i) ?: return@any false
            val date = runCatching { java.time.LocalDate.parse(e.optString("airdate")) }.getOrNull() ?: return@any false
            !date.isBefore(today.minusDays(1)) && (e.isNull("airtime") || e.optString("airtime").isBlank())
        }

        /** Times from a TV channel's list, for the episodes it says they are, where it's on the same day: another day is a later run. */
        fun onTvTimes(list: org.json.JSONArray): Map<Pair<Int, Int>, Long> {
            val out = HashMap<Pair<Int, Int>, Long>()
            for (i in 0 until list.length()) {
                val e = list.optJSONObject(i) ?: continue
                if (e.isNull("airtime") || e.optString("airtime").isBlank()) continue
                // (Two joined into one, or one split up, has no single time.)
                val own = e.optJSONObject("_embedded")?.optJSONArray("episodes")?.takeIf { it.length() == 1 }?.optJSONObject(0) ?: continue
                if (own.optString("airdate").isBlank() || own.optString("airdate") != e.optString("airdate")) continue
                val season = own.optInt("season", -1).takeIf { it > 0 } ?: continue
                val number = if (own.isNull("number")) continue else own.optInt("number", -1).takeIf { it > 0 } ?: continue
                runCatching { java.time.OffsetDateTime.parse(e.optString("airstamp")).toInstant().toEpochMilli() }.getOrNull()?.let { out[season to number] = it }
            }
            return out
        }

        /**
         * Trakt and Simkl give an American show they have no time for midnight on the day: ValFlix would say 11 PM the night
         * before in Chicago for a show that's on at 8 the next evening. The date alone is right, so that's shown instead.
         * The same midnight also comes as plain UTC, or with a European zone on the show, where nothing starts at 5 in the morning.
         * (Not further east: a lot of anime really does start at midnight in Tokyo, or at a time that's midnight in New York.)
         */
        fun noTimeKnown(at: java.time.Instant, zone: java.time.ZoneId): Boolean {
            fun midnight(z: java.time.ZoneId) = at.atZone(z).toLocalTime() == java.time.LocalTime.MIDNIGHT
            val offset = at.atZone(zone).offset.totalSeconds / 3600
            return offset in -10..-4 && midnight(zone) || offset in -10..3 && midnight(NEW_YORK)
        }
        private val NEW_YORK = java.time.ZoneId.of("America/New_York")

        /**
         * A service's time is only trusted when it lands within a day of TMDb's date for the episode
         * (the date is the network's local one, the time is UTC). Further off usually means the
         * services number the episodes differently, so the time belongs to another episode.
         */
        fun sameDay(at: Long, tmdbDate: String): Boolean {
            val date = runCatching { java.time.LocalDate.parse(tmdbDate) }.getOrNull() ?: return true
            val utc = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneOffset.UTC).toLocalDate()
            return kotlin.math.abs(java.time.temporal.ChronoUnit.DAYS.between(date, utc)) <= 1
        }
    }
}
