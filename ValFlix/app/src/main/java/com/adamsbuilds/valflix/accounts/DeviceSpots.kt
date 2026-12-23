package com.adamsbuilds.valflix.accounts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.MediaType

/**
 * Where you stopped in titles the watch provider wouldn't keep (it doesn't know the title, or couldn't be
 * reached): kept on this device, so they still show progress, sit in Continue Watching and can be resumed.
 *
 * The service comes first: its own resume point for the same title is used instead, and a spot here goes once the
 * service takes one, or when it's marked watched or unwatched, or its progress is cleared. Each spot belongs to the
 * provider that turned it down, so switching providers doesn't mix them. Kept for 180 days, at most 200.
 */
class DeviceSpots(private val prefs: Prefs) {
    data class Spot(val percent: Float, val at: Long, val provider: String)

    /** "m:<tmdb>" or "e:<show>:<season>:<episode>" -> spot. Compose state, so cards update by themselves. */
    private var spots by mutableStateOf(read())

    private fun read(): Map<String, Spot> = prefs.str(KEY).split('\n').mapNotNull { line ->
        val p = line.split('@').takeIf { it.size == 4 } ?: return@mapNotNull null
        val at = p[2].toLongOrNull() ?: return@mapNotNull null
        if (System.currentTimeMillis() - at > MAX_AGE_MS) return@mapNotNull null
        p[0] to Spot(p[1].toFloatOrNull() ?: return@mapNotNull null, at, p[3])
    }.toMap()

    private fun save(m: Map<String, Spot>) {
        spots = m
        prefs.set(KEY, m.entries.sortedByDescending { it.value.at }.take(MAX).joinToString("\n") { (k, s) -> "$k@${s.percent}@${s.at}@${s.provider}" })
    }

    private fun key(type: MediaType, id: Int, season: Int?, episode: Int?) = if (type == MediaType.MOVIE) "m:$id" else "e:$id:$season:$episode"

    @Synchronized fun put(provider: String, type: MediaType, id: Int, season: Int?, episode: Int?, percent: Float) =
        save(spots + (key(type, id, season, episode) to Spot(percent, System.currentTimeMillis(), provider)))

    /** Forgets a movie's or episode's spot; a whole season's without [episode], a whole show's without [season]. */
    @Synchronized fun remove(type: MediaType, id: Int, season: Int? = null, episode: Int? = null) {
        val left = spots.filterKeys { k ->
            when {
                type == MediaType.MOVIE -> k != "m:$id"
                season == null -> !k.startsWith("e:$id:")
                episode == null -> !k.startsWith("e:$id:$season:")
                else -> k != "e:$id:$season:$episode"
            }
        }
        if (left.size != spots.size) save(left)
    }

    /** The spots [provider] turned down, by key: how far, in percent. */
    fun percents(provider: String): Map<String, Float> = spots.filterValues { it.provider == provider }.mapValues { it.value.percent }

    fun percent(provider: String, key: String): Float? = spots[key]?.takeIf { it.provider == provider }?.percent

    /** The same as row cards. */
    fun entries(provider: String): List<RowEntry> = spots.filterValues { it.provider == provider }.mapNotNull { (k, s) ->
        val p = k.split(':')
        val id = p.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
        if (p[0] == "m") RowEntry(MediaType.MOVIE, id, progress = s.percent, at = s.at)
        else RowEntry(MediaType.TV, id, p.getOrNull(2)?.toIntOrNull(), p.getOrNull(3)?.toIntOrNull(), s.percent, s.at)
    }

    private companion object {
        const val KEY = "resume.device"
        const val MAX = 200
        const val MAX_AGE_MS = 180L * 24 * 3_600_000L
    }
}
