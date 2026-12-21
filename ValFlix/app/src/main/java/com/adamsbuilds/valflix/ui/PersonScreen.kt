package com.adamsbuilds.valflix.ui

import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.Person
import com.adamsbuilds.valflix.tmdb.Tmdb
import java.time.LocalDate
import java.time.Period
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A cast member's page: photo, short bio, and rows of their movies and shows. */
@Composable
fun PersonScreen(id: Int, name: String) {
    val graph = LocalContext.current.graph
    // Watched marks and "left" counts for the cards here: read the watch provider's lists if they're
    // missing or old (right after switching provider, these screens showed none until a title page was opened).
    LaunchedEffect(Unit) { graph.watch.refresh() }
    val nav = LocalNav.current
    val l = LocalLayout.current
    var person by remember { mutableStateOf<Person?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(id) {
        person = runCatching { graph.tmdb.person(id) }.getOrNull()
        failed = person == null
    }
    val p = person
    val backdrop = p?.let { (it.movies + it.shows).firstOrNull { m -> m.backdropPath != null }?.backdropPath }
    Box(Modifier.fillMaxSize()) {
        BackdropLayer(Tmdb.img(backdrop, "w1280"), dim = 0.7f)
        when {
            p == null && !failed -> Box(Modifier.fillMaxSize()) { Loading(Modifier.align(Alignment.Center), label = name) }
            p == null -> Box(Modifier.fillMaxSize()) {
                Text("Couldn't load $name right now.", color = VF.TextDim, fontSize = l.body, modifier = Modifier.align(Alignment.Center))
            }
            else -> PersonContent(p) { nav.open(it) }
        }
    }
}

private fun prettyDate(iso: String): String = runCatching {
    LocalDate.parse(iso).format(DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.ENGLISH))
}.getOrDefault(iso)

private fun age(birth: String, death: String): Int? = runCatching {
    Period.between(LocalDate.parse(birth), if (death.isNotBlank()) LocalDate.parse(death) else LocalDate.now()).years
}.getOrNull()

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun PersonContent(p: Person, open: (MediaItem) -> Unit) {
    val l = LocalLayout.current
    val firstFocus = remember { FocusRequester() }
    var firstReady by remember { mutableStateOf(false) }
    val rows = listOfNotNull(
        p.movies.takeIf { it.isNotEmpty() }?.let { "Movies" to it },
        p.shows.takeIf { it.isNotEmpty() }?.let { "TV Shows" to it },
        p.crew.takeIf { it.isNotEmpty() }?.let { "Also worked on" to it },
    )
    // Once per visit: the first row leaves and comes back as you scroll, and coming back must not pull focus to it.
    var firstFocusedOnce by remember { mutableStateOf(false) }
    if (firstReady && !firstFocusedOnce) LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(80)
        runCatching { firstFocus.requestFocus() }
        firstFocusedOnce = true
    }
    val listState = rememberLazyListState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val rowSpec = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
    // The page doesn't follow focus on its own: the first row keeps the whole header (photo and
    // bio) in view, and each lower row lines up at the top, like the Home rows.
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides noAutoScroll) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(top = l.safeV, bottom = 60.dp),
    ) {
        item(key = "header") {
            Row(Modifier.fillMaxWidth().padding(horizontal = l.edge).padding(bottom = 8.dp)) {
                val photo = Tmdb.img(p.profilePath, "w342")
                Box(
                    Modifier.width(if (l.isPhone) 110.dp else 150.dp).aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(14.dp)).background(Color(0xFF26262E)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (photo != null) AsyncImage(photo, p.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    else Text(p.name.split(" ").mapNotNull { it.firstOrNull()?.toString() }.take(2).joinToString(""), color = VF.TextDim, fontSize = l.pageTitle)
                }
                Spacer(Modifier.width(24.dp))
                // The bio uses the room down to the bottom of the photo, as whole lines: it stops at the
                // line nearest the photo's bottom edge (a little above or below), never on half a line.
                val density = androidx.compose.ui.platform.LocalDensity.current
                val photoH = (if (l.isPhone) 110.dp else 150.dp) * 1.5f
                var aboveBio by remember { mutableStateOf(0) }
                Column(Modifier.weight(1f)) {
                    Column(Modifier.onSizeChanged { aboveBio = it.height }) {
                    Text(p.name, color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold)
                    val facts = listOfNotNull(
                        p.knownFor.takeIf { it.isNotBlank() }?.let { if (it == "Acting") "Actor" else it },
                        p.birthday.takeIf { it.isNotBlank() }?.let { b ->
                            "Born ${prettyDate(b)}" + (if (p.deathday.isBlank()) age(b, "")?.let { " (age $it)" }.orEmpty() else "")
                        },
                        p.deathday.takeIf { it.isNotBlank() }?.let { d -> "Died ${prettyDate(d)}" + (age(p.birthday, d)?.let { " (age $it)" }.orEmpty()) },
                        p.placeOfBirth.takeIf { it.isNotBlank() },
                    )
                    if (facts.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(facts.joinToString("  ·  "), color = VF.TextDim, fontSize = l.meta)
                    }
                    }
                    if (p.biography.isNotBlank()) {
                        Spacer(Modifier.height(12.dp))
                        val lineH = l.body * 1.4f
                        val lines = with(density) {
                            val room = photoH.toPx() - aboveBio - 12.dp.toPx()
                            if (aboveBio == 0) (if (l.isPhone) 6 else 5) else kotlin.math.round(room / lineH.toPx()).toInt()
                        }.coerceIn(3, 30)
                        AutoScrollText(
                            p.biography, VF.Text.copy(alpha = 0.85f), l.body, lineH,
                            maxLines = lines, modifier = Modifier.fillMaxWidth(0.85f),
                        )
                    }
                }
            }
        }
        rows.forEachIndexed { i, (title, items) ->
            item(key = title) {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowSpec) {
                    Box(Modifier.onFocusChanged { f ->
                        if (f.hasFocus) scope.launch { listState.smoothScrollToItem(if (i == 0) 0 else i + 1) }
                    }) {
                        ShelfRow(
                            title, items, onClick = open,
                            restoreKey = "person:${p.id}:$title",
                            firstFocus = if (i == 0) firstFocus else null,
                            onFirstCardAttached = { if (i == 0) firstReady = it },
                        )
                    }
                }
            }
        }
        if (rows.isEmpty()) item {
            Text("No movies or shows found.", color = VF.TextDim, fontSize = l.body, modifier = Modifier.padding(l.edge))
        }
    }
    }
}
