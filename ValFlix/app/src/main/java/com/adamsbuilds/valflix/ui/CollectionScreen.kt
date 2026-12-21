package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextAlign
import com.adamsbuilds.valflix.tmdb.CollectionHit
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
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
    // Watched marks and "left" counts for the cards here: read the watch provider's lists if they're
    // missing or old (right after switching provider, these screens showed none until a title page was opened).
    LaunchedEffect(Unit) { graph.watch.refresh() }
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
                            val film = next ?: out.firstOrNull()
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
                                // Favorite Collections (Library), kept on this device.
                                val fav = graph.collectionFavorites.has(c.id)
                                PillButton(
                                    if (fav) "Favorited" else "Favorite",
                                    if (fav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                    onClick = {
                                        val now = graph.collectionFavorites.toggle(c.id)
                                        Rows.invalidateFavorites()
                                        Toast.makeText(context, if (now) "Added to Favorite Collections" else "Removed from Favorite Collections", Toast.LENGTH_SHORT).show()
                                    },
                                    focusRequester = if (film == null) playFocus else null,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                    ShelfRow("Films in order", c.parts, onClick = {
                        // The film whose page you came from: back to that page, at the top with Play focused.
                        if (!nav.backIfUnder(Screen.Detail(it.type, it.id), fresh = true)) nav.open(it)
                    })
                }
                RequestFocusOnce(playFocus)
            }
        }
    }
}

/** Collections as poster tiles in a row (search results), each opening its collection page. Edge to edge, like the list tiles. */
@Composable
fun CollectionTilesRow(
    hits: List<CollectionHit>, heading: String = "Collections",
    /** The collection opened last: focus goes back to its tile (once). */
    restoreId: Int? = null, onOpen: (CollectionHit) -> Unit = {}, onRestored: () -> Unit = {},
) {
    val l = LocalLayout.current
    val nav = LocalNav.current
    Column(Modifier.padding(bottom = 10.dp)) {
        Text(heading, color = VF.Text, fontSize = l.rowTitle, fontWeight = FontWeight.SemiBold)
        LazyRow(
            contentPadding = PaddingValues(horizontal = l.edge, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(l.gap),
            modifier = Modifier.layout { measurable, constraints ->
                val extra = l.edge.roundToPx() * 2
                val p = measurable.measure(constraints.copy(minWidth = constraints.maxWidth + extra, maxWidth = constraints.maxWidth + extra))
                layout(constraints.maxWidth, p.height) { p.place(-extra / 2, 0) }
            },
        ) {
            items(hits.distinctBy { it.id }, key = { "col:${it.id}" }) { c ->
                Column(Modifier.width(l.posterWidth)) {
                    val fr = if (restoreId == c.id) remember { FocusRequester() } else null
                    if (fr != null) LaunchedEffect(Unit) {
                        kotlinx.coroutines.delay(120)
                        if (runCatching { fr.requestFocus() }.isSuccess) onRestored()
                    }
                    Focusable(onClick = { onOpen(c); nav.push(Screen.Collection(c.id)) }, focusRequester = fr, shape = RoundedCornerShape(12.dp), scale = 1.06f) { _ ->
                        Box(Modifier.width(l.posterWidth).aspectRatio(2f / 3f).background(Color(0xFF26262E)), contentAlignment = Alignment.Center) {
                            val url = Tmdb.img(c.posterPath, "w342")
                            if (url != null) AsyncImage(url, c.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                            else Text(c.name, color = VF.TextDim, fontSize = l.small, textAlign = TextAlign.Center, modifier = Modifier.padding(8.dp))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(c.name, color = VF.Text, fontSize = l.small, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
