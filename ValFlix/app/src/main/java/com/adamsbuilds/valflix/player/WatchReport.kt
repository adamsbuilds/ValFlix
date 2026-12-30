package com.adamsbuilds.valflix.player

import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.accounts.WatchEvent
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.ui.Rows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Where to start, and saving where you got to, when something other than the built-in player plays. */
object WatchReport {
    /** Tells your accounts, then brings check marks and rows up to date. */
    fun send(graph: AppGraph, event: WatchEvent) {
        val providers = graph.providers
        val watch = graph.watch
        val tmdb = graph.tmdb
        Rows.playbackUpdateStarted()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                // The watch provider, plus every other linked service when "Keep other accounts in sync" is on.
                providers.scrobble(event)
                // Drop the provider's watched state so check marks include what was just finished…
                watch.invalidate(if (event.type == MediaType.TV) event.tmdbId else null)
                // …and with a service as the provider (its check marks and progress are what's shown), read it again
                // now, so the page you go back to is up to date.
                if (!providers.showsLocalProgress) {
                    runCatching { watch.refresh(force = true, played = event.type) }
                    if (event.type == MediaType.TV) runCatching { watch.loadShow(event.tmdbId, tmdb.details(MediaType.TV, event.tmdbId)?.imdbId, force = true) }
                }
            } finally {
                // Pages waiting on this load now (or reload, if one was already up).
                Rows.playbackUpdateDone()
            }
        }
    }

    private fun key(graph: AppGraph, r: PlayRequest) = graph.prefs.progressKey(r.tmdbId, r.season, r.episode)

    /** How long it is, as far as known before it plays: from the last time, else TMDb's running time. 0 = not known. */
    fun length(graph: AppGraph, r: PlayRequest): Long {
        graph.prefs.getProgress(key(graph, r))?.second?.takeIf { it > 5 * 60_000 }?.let { return it }
        val d = PlaybackSession.details?.takeIf { it.item.id == r.tmdbId } ?: return 0L
        val minutes = if (r.type == MediaType.TV) PlaybackSession.episode?.takeIf { it.season == r.season && it.number == r.episode }?.runtime ?: 0 else d.runtime
        return minutes * 60_000L
    }

    /** Where to start (ms): the last copy's spot, else an account's, else ValFlix's own when it's the watch provider. */
    fun startAt(graph: AppGraph, r: PlayRequest): Long {
        if (r.startOver) return 0L
        r.resumeMs?.let { return if (it > 60_000) it else 0L }
        r.resumePercent?.takeIf { it in 2f..92f }?.let { return (length(graph, r) * it / 100f).toLong() }
        val own = when {
            r.tmdbId < 0 -> graph.prefs.str("cloudpos.${r.tmdbId}").split("|").let { p -> (p.getOrNull(0)?.toLongOrNull() ?: 0L) to (p.getOrNull(1)?.toLongOrNull() ?: 0L) }
            graph.providers.showsLocalProgress -> graph.prefs.getProgress(key(graph, r))
            else -> null
        } ?: return 0L
        return own.first.takeIf { it > 60_000 && (own.second <= 0 || it < own.second * ResumeSpot.DONE) } ?: 0L
    }

    /** The spot there is now, which a copy that hardly plays can't move back ([ResumeSpot.keep]). */
    fun known(graph: AppGraph, r: PlayRequest): Long = startAt(graph, r).takeIf { it > 0 }
        ?: graph.prefs.getProgress(key(graph, r))?.takeIf { (p, d) -> d > 0 && p < d * ResumeSpot.DONE }?.first ?: 0L

    private fun finished(pos: Long, dur: Long) = dur > 5 * 60_000 && pos >= dur * 0.9

    /** Saves the spot on this device. Returns it as saved. */
    fun save(graph: AppGraph, r: PlayRequest, at: Long, dur: Long, known: Long, playedMs: Long): Long {
        val pos = ResumeSpot.keep(at, dur, known, playedMs)
        val done = finished(pos, dur)
        PlaybackSession.spot = ResumeSpot(key(graph, r), if (done) dur else pos, dur, System.currentTimeMillis())
        if (r.tmdbId < 0) graph.prefs.set("cloudpos.${r.tmdbId}", if (done) "" else "$pos|$dur")
        else graph.prefs.saveProgress(key(graph, r), if (done) dur else pos, dur, r.meta)
        return pos
    }

    /** It stopped at [at]: saved here, and sent to your accounts. */
    fun stopped(graph: AppGraph, r: PlayRequest, at: Long, dur: Long, known: Long, playedMs: Long) {
        if (dur <= 0) return
        val pos = save(graph, r, at, dur, known, playedMs)
        if (r.tmdbId < 0) return
        val done = finished(pos, dur)
        send(graph, WatchEvent(r.type, r.tmdbId, r.season, r.episode, if (done) 100.0 else pos * 100.0 / dur, if (done) dur else pos, dur))
    }
}
