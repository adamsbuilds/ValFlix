package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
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
        val (imdb, tvdb) = tmdb.showIds(tmdbId)
        val lookup = imdb?.let { "imdb=$it" } ?: tvdb?.let { "thetvdb=$it" } ?: return null
        val show = Http.get("$TVMAZE_API/lookup/shows?$lookup", timeoutSec = 10)
        if (!show.ok) return if (show.code == 404) emptyMap() else null
        val id = runCatching { org.json.JSONObject(show.body).optInt("id") }.getOrNull()?.takeIf { it > 0 } ?: return null
        val res = Http.get("$TVMAZE_API/shows/$id/episodes", timeoutSec = 10)
        if (!res.ok) return null
        val episodes = runCatching { org.json.JSONArray(res.body) }.getOrNull() ?: return null
        return parseTvmaze(episodes)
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
        AppLog.i("airtimes", "show $tmdbId: ${times?.size ?: "no"} episode times from $source")
        // A failed lookup is tried again sooner than a good one.
        cache[key] = (if (times == null) now - TTL + RETRY else now) to (times ?: emptyMap())
        return times ?: emptyMap()
    }

    companion object {
        private const val TTL = 24 * 60 * 60_000L
        private const val RETRY = 10 * 60_000L
        private const val TVMAZE = "tvmaze"
        private const val TVMAZE_API = "https://api.tvmaze.com"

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
