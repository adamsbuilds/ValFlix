package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.widget.Toast
import coil.compose.AsyncImage
import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.MovieCollection
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.launch

/** Which films of a collection you've seen, and the one to play next (the first one out that you haven't). */
internal fun collectionProgress(graph: AppGraph, c: MovieCollection): Pair<Int, MediaItem?> {
    val out = c.released()
    val watched = out.count { graph.watch.movie(it.id).watched }
    return watched to out.firstOrNull { !graph.watch.movie(it.id).watched }
}

/** Plays one film of a collection: its sources, picking up where you stopped if you'd started it. */
internal suspend fun playCollectionFilm(graph: AppGraph, nav: Nav, film: MediaItem): Boolean {
    val d = runCatching { graph.tmdb.details(MediaType.MOVIE, film.id) }.getOrNull() ?: return false
    val p = graph.watch.movie(film.id).progress
    nav.push(Screen.Sources(d, null, resumePercent = p?.takeIf { it in 0.02f..0.92f }?.let { it * 100f }))
    return true
}

/** A movie collection (box set): artwork, what it is, how much you've watched, Play next, and its films in order. */
@Composable
fun CollectionScreen(id: Int) {
    val context = LocalContext.current
    val graph = context.graph
    val nav = LocalNav.current
    val l = LocalLayout.current
    val scope = rememberCoroutineScope()
    var collection by remember { mutableStateOf<MovieCollection?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(id) {
        collection = runCatching { graph.tmdb.collection(id) }.getOrNull()
        failed = collection == null
    }
    val c = collection
    Box(Modifier.fillMaxSize()) {
        BackdropLayer(Tmdb.img(c?.backdropPath ?: c?.parts?.firstOrNull { it.backdropPath != null }?.backdropPath, "w1280"), dim = 0.35f)
        when {
            c == null && !failed -> Loading(Modifier.align(Alignment.Center))
            c == null -> Text("Couldn't load this collection right now.", color = VF.TextDim, fontSize = l.body, modifier = Modifier.align(Alignment.Center))
            else -> {
                val playFocus = remember { FocusRequester() }
                val (watched, next) = collectionProgress(graph, c)
                val out = c.released()
                Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(top = l.safeV, bottom = 40.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = l.edge)) {
                        Box(
                            Modifier.width(if (l.isPhone) 110.dp else 160.dp).aspectRatio(2f / 3f)
                                .clip(RoundedCornerShape(14.dp)).background(Color(0xFF26262E)),
                        ) {
                            Tmdb.img(c.posterPath, "w342")?.let { AsyncImage(it, c.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                        }
                        Spacer(Modifier.width(24.dp))
                        Column(Modifier.weight(1f)) {
                            Text(c.name, color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold, maxLines = 2)
                            Spacer(Modifier.height(6.dp))
                            val years = out.mapNotNull { it.year.takeIf { y -> y.isNotBlank() } }.let { ys ->
                                if (ys.isEmpty()) "" else if (ys.first() == ys.last()) ys.first() else "${ys.first()}–${ys.last()}"
                            }
                            val coming = c.parts.size - out.size
                            Text(
                                listOfNotNull(
                                    "${c.parts.size} films",
                                    years.takeIf { it.isNotBlank() },
                                    if (out.isNotEmpty()) "$watched of ${out.size} watched" else null,
                                    if (coming > 0) "$coming coming" else null,
                                ).joinToString("  ·  "),
                                color = VF.TextDim, fontSize = l.meta,
                            )
                            if (c.overview.isNotBlank()) {
                                Spacer(Modifier.height(12.dp))
                                Text(c.overview, color = VF.Text.copy(alpha = 0.85f), fontSize = l.body, maxLines = if (l.isPhone) 6 else 4,
                                    overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth(0.9f))
                            }
                            Spacer(Modifier.height(16.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                val film = next ?: out.firstOrNull()
                                if (film != null) {
                                    val label = when {
                                        next == null -> "Watch again: ${film.title}"
                                        watched == 0 -> "Play ${film.title}"
                                        else -> "Play next: ${film.title}"
                                    }
                                    PillButton(label, onClick = {
                                        scope.launch {
                                            if (!playCollectionFilm(graph, nav, film))
                                                Toast.makeText(context, "Couldn't load ${film.title} right now.", Toast.LENGTH_SHORT).show()
                                        }
                                    }, focusRequester = playFocus, primary = true)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                    ShelfRow("Films in order", c.parts, onClick = { nav.open(it) }, firstFocus = if (out.isEmpty()) playFocus else null)
                }
                RequestFocusOnce(playFocus)
            }
        }
    }
}
