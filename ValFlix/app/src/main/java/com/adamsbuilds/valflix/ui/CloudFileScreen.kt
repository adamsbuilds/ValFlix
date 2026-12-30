package com.adamsbuilds.valflix.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.adamsbuilds.valflix.debrid.CloudRef
import com.adamsbuilds.valflix.debrid.FilePick
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.player.PlayRequest
import com.adamsbuilds.valflix.player.Playback
import com.adamsbuilds.valflix.tmdb.MediaType

/**
 * A file in your debrid cloud that couldn't be matched to a title (its card in a cloud row): gets its
 * link and plays it as it is, then steps back to the row. It keeps its own resume point.
 */
@Composable
fun CloudFileScreen(id: Int) {
    val context = LocalContext.current
    val graph = context.graph
    val nav = LocalNav.current
    val cloud = graph.sources.cloud
    val raw = cloud.rawFile(id)
    val service = raw?.let { cloud.service(it.service) }
    LaunchedEffect(id) {
        if (raw == null || service == null) {
            Toast.makeText(context, "That file isn't in your cloud list any more.", Toast.LENGTH_SHORT).show()
            nav.back()
            return@LaunchedEffect
        }
        val file = raw.file ?: runCatching { service.cloudFiles(raw.item) }.getOrDefault(emptyList())
            .filter { FilePick.isVideo(it.path) }.maxByOrNull { it.bytes }
        val url = file?.let { cloud.link(service, CloudRef(service.id, raw.item.id, it.id, it.path, it.link)) }
        if (url == null) {
            Toast.makeText(context, "${service.name} didn't give a link for that file.", Toast.LENGTH_LONG).show()
        } else {
            val req = PlayRequest(url, raw.title, "${service.name} Cloud", MediaType.MOVIE, id, null, null, meta = "")
            val with = com.adamsbuilds.valflix.player.PlayerApps.chosen(context, graph.prefs)
            if (with is com.adamsbuilds.valflix.player.PlayWith.App) Playback.other(context, req, with.app) else Playback.builtIn(context, req)
        }
        nav.back()
    }
    Box(Modifier.fillMaxSize().background(VF.Bg), contentAlignment = Alignment.Center) {
        Loading(label = "Opening it from your ${service?.name ?: "debrid"} cloud…")
    }
}
