package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb

/**
 * Which service is the watch provider, and where watched changes go.
 *
 * The provider (Settings › Accounts › Watch provider) drives what ValFlix shows: check marks,
 * resume points, Next Up and the personal rows. ValFlix's own tracking on this device is always
 * one of the choices, and the one used when nothing is linked.
 *
 * - New installs start on ValFlix (this device). Existing installs keep what they had: Trakt if it
 *   was linked (Simkl next), otherwise ValFlix. That choice is saved the first time it's read.
 * - Linking a service when no other is linked makes it the provider straight away; linking one when
 *   another is already linked asks first ([afterLink] says when to ask).
 * - Unlinking the provider moves to another linked service, or back to ValFlix.
 * - Watched marks, unwatched marks and plays go to the provider only. Services number some shows
 *   differently (anime, anthologies) and can already sync with each other on their own websites, so
 *   ValFlix doesn't copy history between them.
 */
class WatchProviders(
    private val prefs: Prefs,
    /** Every service that can be the provider, apart from ValFlix itself. */
    val services: List<WatchTracker>,
    val local: LocalTracker,
) {
    /** The id saved in Settings ("local", "trakt", "simkl", "mdblist", "punchplay", "wetrakr"). */
    val selectedId: String
        get() {
            val saved = prefs.str(KEY)
            if (saved.isNotBlank()) return saved
            // First read: keep what this install had before there was a choice.
            val initial = services.firstOrNull { it.id == "trakt" && it.linked }?.id
                ?: services.firstOrNull { it.id == "simkl" && it.linked }?.id
                ?: LocalTracker.ID
            prefs.set(KEY, initial)
            return initial
        }

    fun select(id: String) = prefs.set(KEY, id)

    /** The provider in use: the chosen service while it's linked, otherwise ValFlix. */
    val current: WatchTracker
        get() {
            val id = selectedId
            return services.firstOrNull { it.id == id && it.linked } ?: local
        }

    fun linkedServices(): List<WatchTracker> = services.filter { it.linked }

    /** What Settings offers: ValFlix, then each linked service. */
    fun choices(): List<WatchTracker> = listOf<WatchTracker>(local) + linkedServices()

    /** Where a watched change goes: the watch provider only. */
    fun writeTargets(): List<WatchTracker> = listOf(current)

    /** Dropped shows and movies (Continue Watching / Next Episode › Drop). */
    val drops = Drops(prefs)

    /** Where you stopped in titles the provider wouldn't keep. */
    val spots = DeviceSpots(prefs)

    /**
     * Call after [id] was linked. Makes it the provider when it's the only linked service and returns
     * false; returns true when another service is already linked, so the user should be asked.
     */
    fun afterLink(id: String): Boolean {
        val others = linkedServices().filter { it.id != id }
        if (others.isEmpty()) { select(id); return false }
        return current.id != id
    }

    /** Call after [id] was unlinked: if it was the provider, another linked service (or ValFlix) takes over. */
    fun afterUnlink(id: String) {
        if (selectedId != id) return
        select(linkedServices().firstOrNull { it.id != id }?.id ?: LocalTracker.ID)
    }

    /**
     * True when ValFlix's own saved positions are what's shown (the provider is ValFlix). With a service as
     * the provider, check marks and progress come only from that service; the device still saves positions,
     * unseen, so switching back to ValFlix loses nothing.
     */
    val showsLocalProgress: Boolean get() = current is LocalTracker

    private fun what(type: MediaType, id: Int, season: Int?, episode: Int?) = when {
        type == MediaType.MOVIE -> "movie $id"
        season == null -> "show $id"
        episode == null -> "show $id season $season"
        else -> "show $id S${season}E$episode"
    }

    private fun note(t: WatchTracker, action: String, ok: Boolean) {
        if (t is LocalTracker) return
        AppLog.i("watch", "${t.name}: $action -> ${if (ok) "saved" else "refused"}")
    }

    /** The services that turned down the last Mark as watched / unwatched (empty when all took it). */
    @Volatile var refusedBy: List<String> = emptyList()
        private set

    /** True when every target took it ([refusedBy] names the ones that didn't). */
    suspend fun markWatched(type: MediaType, id: Int, season: Int? = null, episode: Int? = null): Boolean =
        writeTargets().also { spots.remove(type, id, season, episode) }.map { t ->
            t to runCatching { t.markWatched(type, id, season, episode) }.getOrDefault(false)
                .also { note(t, "marked ${what(type, id, season, episode)} watched", it) }
        }.let { results -> refusedBy = results.filter { !it.second }.map { it.first.name }; refusedBy.isEmpty() }

    suspend fun markUnwatched(type: MediaType, id: Int, season: Int? = null, episode: Int? = null): Boolean =
        writeTargets().also { spots.remove(type, id, season, episode) }.map { t ->
            t to runCatching { t.markUnwatched(type, id, season, episode) }.getOrDefault(false)
                .also { note(t, "marked ${what(type, id, season, episode)} unwatched", it) }
        }.let { results -> refusedBy = results.filter { !it.second }.map { it.first.name }; refusedBy.isEmpty() }

    /** [done] when every service took it, otherwise which ones didn't. */
    fun outcome(ok: Boolean, done: String): String =
        if (ok) done else "$done here, but ${refusedBy.joinToString(" and ")} didn't take it. Check Settings › Accounts"

    suspend fun clearPlayback(type: MediaType, id: Int, season: Int? = null, episode: Int? = null) {
        spots.remove(type, id, season, episode)
        writeTargets().forEach { t ->
            runCatching { t.clearPlayback(type, id, season, episode) }
            if (t !is LocalTracker) AppLog.i("watch", "${t.name}: cleared progress of ${what(type, id, season, episode)}")
        }
    }

    suspend fun scrobble(event: WatchEvent) {
        val pct = "%.0f%%".format(java.util.Locale.US, event.progressPct)
        // Backed out straight away: nothing worth recording. Under 2% isn't shown as progress in ValFlix either,
        // but Trakt kept it, and its site then listed the title in Continue Watching (even one already watched).
        if (event.progressPct < 2.0) {
            writeTargets().forEach { t -> runCatching { t.dropLive(event) } }
            com.adamsbuilds.valflix.core.AppLog.i("watch", "${current.name}: stopped ${what(event.type, event.tmdbId, event.season, event.episode)} at $pct -> not sent (under 2%)")
            return
        }
        writeTargets().forEach { t ->
            val ok = runCatching { t.scrobble(event) }.getOrDefault(false)
            note(t, "stopped ${what(event.type, event.tmdbId, event.season, event.episode)} at $pct", ok)
            // Not taken (a title it doesn't know, or it couldn't be reached): the spot is kept on this device.
            if (!ok && t !is LocalTracker && event.progressPct <= 92.0) {
                spots.put(t.id, event.type, event.tmdbId, event.season, event.episode, event.progressPct.toFloat())
                AppLog.i("watch", "${what(event.type, event.tmdbId, event.season, event.episode)}: $pct kept on this device instead")
            } else spots.remove(event.type, event.tmdbId, event.season, event.episode)
        }
        // Played again: a dropped show or movie isn't dropped any more.
        runCatching {
            if (drops.isDropped(current, event.type, event.tmdbId)) drops.undrop(current, event.type, event.tmdbId, "played again")
        }
    }

    /** While playing: to the services that follow along live (WeTrakr's Now Playing). */
    suspend fun playing(event: WatchEvent, playing: Boolean) {
        writeTargets().forEach { t -> runCatching { t.playing(event, playing) } }
    }

    companion object {
        const val KEY = "watch.provider"
    }
}

/**
 * ValFlix's own tracking on this device: resume points and watched marks are the saved progress
 * entries (the callers write those for a movie, an episode or a season), so this only has to fill in
 * a whole show at once.
 */
class LocalTracker(private val prefs: Prefs, private val tmdb: Tmdb) : WatchTracker {
    override val id = ID
    override val name = "ValFlix (this device)"
    override val linked = true

    override suspend fun markWatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean {
        if (type != MediaType.TV || season != null) return true
        val d = tmdb.details(MediaType.TV, tmdbId) ?: return false
        val eps = AiredEpisodes.of(tmdb, d.seasons.map { it.number }.filter { it > 0 }, tmdbId)
        if (eps.isEmpty()) return false
        val meta = listOf(MediaType.TV.path, tmdbId.toString(), d.item.title, d.item.backdropPath ?: "", d.item.posterPath ?: "").joinToString("|")
        prefs.markWatchedLocally(eps.map { prefs.progressKey(tmdbId, it.season, it.number) }, meta)
        return true
    }

    override suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) = true
    override suspend fun clearPlayback(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) {}

    companion object { const val ID = "local" }
}

/** Aired episodes, oldest first: for services that mark a season or a whole show one episode at a time. */
object AiredEpisodes {
    suspend fun of(tmdb: Tmdb, seasons: List<Int>, showId: Int): List<Episode> {
        val today = java.time.LocalDate.now().toString()
        return seasons.sorted().flatMap { n -> runCatching { tmdb.season(showId, n) }.getOrDefault(emptyList()) }
            .filter { it.airDate.isBlank() || it.airDate.take(10) <= today }
            .sortedWith(compareBy({ it.season }, { it.number }))
    }

    /** One season, or every regular season when [season] is null. */
    suspend fun forMark(tmdb: Tmdb, showId: Int, season: Int?): List<Episode> {
        val seasons = if (season != null) listOf(season)
        else tmdb.details(MediaType.TV, showId)?.seasons?.map { it.number }?.filter { it > 0 }.orEmpty()
        return of(tmdb, seasons, showId)
    }
}
