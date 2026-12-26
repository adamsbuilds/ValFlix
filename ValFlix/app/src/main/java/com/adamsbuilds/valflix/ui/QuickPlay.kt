package com.adamsbuilds.valflix.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.accounts.NextUp
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Continue Watching, Next Episode and Movies in Progress cards skip the details page: straight to
 * sources (which autoplay or not, per the setting), asking first whether to resume when part-watched.
 * A movie in a debrid cloud row plays its cloud copy straight away the same way; a show opens its page, where
 * the episodes in the cloud are marked.
 */
object QuickPlay {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var busy = false

    data class Pending(val details: Details, val episode: Episode?, val point: ResumePoint, val cloud: String? = null)

    var pending by mutableStateOf<Pending?>(null)
        private set

    fun start(context: Context, nav: Nav, item: MediaItem, cloud: String? = null) {
        if (busy) return
        if (cloud != null && item.type == MediaType.TV) { nav.open(item); return }
        val app = context.applicationContext
        val graph = context.graph
        busy = true
        scope.launch {
            try {
                val d = runCatching { graph.tmdb.details(item.type, item.id) }.getOrNull()
                if (d == null) { toast(app, "Couldn't load this title."); return@launch }
                val ep = if (item.type == MediaType.MOVIE) null else {
                    val numbers = episodeOfCard(item)
                    val found = numbers?.let { (s, e) -> runCatching { graph.tmdb.season(item.id, s) }.getOrDefault(emptyList()).firstOrNull { it.number == e } }
                    // Nothing new to watch (caught up or finished): open the show, which says so, rather than restart it.
                    found ?: runCatching { NextUp.plan(graph, d) }.getOrNull()?.takeIf { !it.rewatch }?.episode
                }
                if (item.type == MediaType.TV && ep == null) { nav.open(item); return@launch }
                if (item.type == MediaType.TV) runCatching { graph.watch.loadShow(item.id, d.imdbId) }
                val r = resumePoint(graph, item.id, ep)
                if (r == null) nav.push(Screen.Sources(d, ep, autoStart = cloud != null, playCloud = cloud)) else pending = Pending(d, ep, r, cloud)
            } finally {
                busy = false
            }
        }
    }

    fun clear() { pending = null }

    private fun toast(context: Context, msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
}

/**
 * Where playback would pick up: with ValFlix as the watch provider, its own resume point; with a service
 * as the provider, that service's (as a percent).
 */
fun resumePoint(graph: AppGraph, id: Int, ep: Episode?): ResumePoint? {
    if (graph.providers.showsLocalProgress) graph.prefs.getProgress(graph.prefs.progressKey(id, ep?.season, ep?.number))?.let { (pos, dur) ->
        if (pos > 60_000 && (dur <= 0 || pos.toDouble() / dur < 0.92)) return ResumePoint(pos, null)
    }
    val mark = if (ep == null) graph.watch.movie(id) else graph.watch.episode(id, ep.season, ep.number)
    val p = mark.progress
    return if (p != null && p in 0.02f..0.92f) ResumePoint(null, p * 100f) else null
}

@Composable
fun QuickPlayHost() {
    val p = QuickPlay.pending ?: return
    val nav = LocalNav.current
    ResumeDialog(
        point = p.point,
        onResume = { QuickPlay.clear(); nav.push(Screen.Sources(p.details, p.episode, resumePercent = p.point.percent, autoStart = p.cloud != null, playCloud = p.cloud)) },
        onStartOver = { QuickPlay.clear(); nav.push(Screen.Sources(p.details, p.episode, startOver = true, autoStart = p.cloud != null, playCloud = p.cloud)) },
        onDismiss = { QuickPlay.clear() },
    )
}
