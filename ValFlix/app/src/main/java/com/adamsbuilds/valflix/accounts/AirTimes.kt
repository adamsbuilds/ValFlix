package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import java.util.concurrent.ConcurrentHashMap

/**
 * Exact air times for upcoming episodes (TMDb only has dates). Trakt is asked first, or Simkl when it's
 * the Main account; the other only fills in episodes the first doesn't have, so one service's times win
 * and the two never disagree on screen. Neither needs a sign-in. Kept for a few hours per show.
 */
class AirTimes(private val trakt: Trakt, private val simkl: Simkl, private val providers: WatchProviders) {
    private val cache = ConcurrentHashMap<String, Pair<Long, Map<Pair<Int, Int>, Long>>>()

    /** Times (epoch ms) by (season, episode) for [wanted], as far as the services know them. */
    suspend fun forShow(tmdbId: Int, wanted: Collection<Pair<Int, Int>>): Map<Pair<Int, Int>, Long> {
        val order = if (providers.current.id == simkl.id) listOf(simkl.id, trakt.id) else listOf(trakt.id, simkl.id)
        var times = emptyMap<Pair<Int, Int>, Long>()
        for (source in order) {
            // The earlier service's times stay; the next only adds ones that are missing.
            times = fetch(source, tmdbId) + times
            if (wanted.all { it in times }) break
        }
        return times
    }

    private suspend fun fetch(source: String, tmdbId: Int): Map<Pair<Int, Int>, Long> {
        val key = "$source:$tmdbId"
        val now = System.currentTimeMillis()
        cache[key]?.let { (at, times) -> if (now - at < TTL) return times }
        val times = try {
            if (source == simkl.id) simkl.airTimes(tmdbId) else trakt.airTimes(tmdbId)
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

    private companion object {
        const val TTL = 6 * 60 * 60_000L
        const val RETRY = 10 * 60_000L
    }
}
