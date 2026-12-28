package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.ReleaseLine
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * A title's Info: a short Details block on its page (the facts people ask for most), and an Info page
 * with everything else TMDb has, in sections like Settings: Overview, Release, People, Production,
 * Ratings, Yours and Links. Everything comes from the title's TMDb answer the page already has.
 */

private fun infoDate(iso: String): String = runCatching {
    LocalDate.parse(iso.take(10)).format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH))
}.getOrDefault(iso)

private fun money(v: Long): String = "$" + String.format(Locale.US, "%,d", v)

private fun runtimeText(min: Int): String = if (min <= 0) "" else if (min < 60) "${min}m" else "${min / 60}h ${min % 60}m"

/** The release people mean by "released": in theaters in the device's country, else the US, else the first. */
private fun mainRelease(d: Details): ReleaseLine? {
    val r = d.info.releases.filter { it.date.isNotBlank() }
    val home = Locale.getDefault().country.uppercase()
    fun pick(code: String) = r.filter { it.countryCode == code }.let { c ->
        c.firstOrNull { it.kind == "In theaters" } ?: c.firstOrNull { it.kind.startsWith("In theaters") } ?: c.firstOrNull { it.kind == "Digital" } ?: c.firstOrNull()
    }
    return pick(home) ?: pick("US") ?: r.minByOrNull { it.date }
}

/** "PG-13 (US)": the age rating in the device's country, else the US. */
private fun ratedText(d: Details): String {
    val home = Locale.getDefault().country.uppercase()
    val r = d.info.releases.firstOrNull { it.countryCode == home && it.rating.isNotBlank() }
        ?: d.info.releases.firstOrNull { it.countryCode == "US" && it.rating.isNotBlank() }
    return r?.let { "${it.rating} (${it.countryCode})" } ?: d.certification
}

/** On digital or disc yet (in the device's country or the US)? */
private fun homeRelease(d: Details): String {
    val home = Locale.getDefault().country.uppercase()
    val today = LocalDate.now().toString()
    val out = d.info.releases.filter { (it.countryCode == home || it.countryCode == "US") && it.date.isNotBlank() && it.date <= today }.map { it.kind }.toSet()
    return listOfNotNull("digital".takeIf { "Digital" in out }, "disc".takeIf { "Disc" in out }).joinToString(" & ").let { if (it.isBlank()) "" else "on $it" }
}

/** The Details block's facts: label → value, only those TMDb has. */
fun detailsFacts(d: Details): List<Pair<String, String>> {
    val i = d.info
    val movie = d.item.type == MediaType.MOVIE
    val release = mainRelease(d)
    return listOfNotNull(
        i.originCountries.takeIf { it.isNotEmpty() }?.let { (if (it.size > 1) "Countries of origin" else "Country of origin") to it.joinToString(", ") },
        i.originalLanguage.takeIf { it.isNotBlank() }?.let { "Original language" to it },
        if (movie) release?.let { "Released (${it.countryCode})" to infoDate(it.date) + " · " + it.kind.lowercase() }
            ?: i.released.takeIf { it.isNotBlank() }?.let { "Released" to infoDate(it) }
        else i.released.takeIf { it.isNotBlank() }?.let { "First aired" to infoDate(it) },
        ratedText(d).takeIf { it.isNotBlank() }?.let { "Rated" to it },
        runtimeText(d.runtime).takeIf { it.isNotBlank() }?.let { (if (movie) "Runtime" else "Episode length") to it },
        if (movie) i.studios.takeIf { it.isNotEmpty() }?.let { "Studio" to it.take(2).joinToString(", ") }
        else i.networks.takeIf { it.isNotEmpty() }?.let { "Network" to it.take(2).joinToString(", ") },
        if (movie) i.crew.firstOrNull { it.job == "Director" }?.let { "Director" to it.names.take(2).joinToString(", ") }
        else i.createdBy.takeIf { it.isNotEmpty() }?.let { "Created by" to it.take(3).joinToString(", ") },
        d.status.takeIf { it.isNotBlank() }?.let { st ->
            "Status" to listOf(st, if (movie) homeRelease(d) else if (i.seasons > 0) "${i.seasons} season" + (if (i.seasons == 1) "" else "s") else "")
                .filter { it.isNotBlank() }.joinToString(" · ")
        },
    )
}

/** One fact: a small label over its value. */
@Composable
private fun Fact(label: String, value: String, modifier: Modifier = Modifier, focused: Boolean = false) {
    val l = LocalLayout.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = if (focused) Color.Black.copy(alpha = 0.6f) else VF.TextFaint, fontSize = l.small)
        Text(value, color = if (focused) Color.Black else VF.Text, fontSize = l.body, fontWeight = FontWeight.Medium)
    }
}

/** The Details block under More Like This: the most asked facts, and More info for the rest. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailsBlock(d: Details, onMore: () -> Unit, onFocus: () -> Unit) {
    val l = LocalLayout.current
    val facts = remember(d) { detailsFacts(d) }
    Column(Modifier.fillMaxWidth().padding(horizontal = l.edge), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Details", color = VF.Text, fontSize = l.rowTitle, fontWeight = FontWeight.SemiBold)
        if (facts.isNotEmpty()) {
            val columns = if (l.isPhone) 2 else 4
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp), maxItemsInEachRow = columns) {
                facts.forEach { (label, value) ->
                    Box(Modifier.weight(1f).background(VF.Glass, RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Fact(label, value)
                    }
                }
                // Short last row: empty cells keep the cards the same width.
                repeat((columns - facts.size % columns) % columns) { Spacer(Modifier.weight(1f)) }
            }
        }
        Box(Modifier.onFocusChanged { if (it.hasFocus) onFocus() }) { PillButton("More info", onClick = onMore) }
        Spacer(Modifier.height(l.safeV))
    }
}

private enum class InfoSection(val title: String) { OVERVIEW("Overview"), RELEASE("Release"), PEOPLE("People"), PRODUCTION("Production"), RATINGS("Ratings"), YOURS("Yours"), LINKS("Links") }

/** The Info page: section names on the left (a row on top on phones), the section's facts on the right. */
@Composable
fun InfoScreen(type: MediaType, id: Int) {
    val graph = LocalContext.current.graph
    val l = LocalLayout.current
    var details by remember { mutableStateOf<Details?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(type, id) {
        details = runCatching { graph.tmdb.details(type, id) }.getOrNull()
        failed = details == null
    }
    val d = details
    Box(Modifier.fillMaxSize().background(VF.Bg)) {
        when {
            d == null && !failed -> Loading(Modifier.align(Alignment.Center))
            d == null -> Text("Couldn't load this title's info right now.", color = VF.TextDim, fontSize = l.body, modifier = Modifier.align(Alignment.Center))
            else -> InfoContent(d)
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun InfoContent(d: Details) {
    val l = LocalLayout.current
    var section by remember { mutableIntStateOf(0) }
    val first = remember { FocusRequester() }
    val year = d.item.year.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
    Column(Modifier.fillMaxSize().padding(top = l.safeV + l.topInset, start = l.edge, end = l.edge)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(d.item.title + year, color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold, maxLines = 2)
            Spacer(Modifier.width(12.dp))
            Text("Info", color = VF.TextDim, fontSize = l.meta)
        }
        Spacer(Modifier.height(16.dp))
        if (l.isPhone) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(InfoSection.entries) { i, s ->
                    SectionButton(s.title, i == section, if (i == 0) first else null) { section = i }
                }
            }
            Spacer(Modifier.height(12.dp))
            SectionBody(d, InfoSection.entries[section], Modifier.fillMaxSize())
        } else {
            // As in Settings: Left from a section's lines comes back to that section (not the nearest one),
            // and Right from the sections starts at the section's first line.
            val sectionFocus = remember { List(InfoSection.entries.size) { i -> if (i == 0) first else FocusRequester() } }
            val firstLine = remember(section) { FirstLine() }
            Row(Modifier.fillMaxSize()) {
                Column(
                    Modifier.width(220.dp)
                        .focusProperties { enter = { sectionFocus.getOrNull(section) ?: FocusRequester.Default } }
                        .focusGroup(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    InfoSection.entries.forEachIndexed { i, s ->
                        // Moving onto a section shows it (no need to press OK), as in Settings.
                        SectionButton(s.title, i == section, sectionFocus[i], onFocus = { section = i }) { section = i }
                    }
                }
                Spacer(Modifier.width(28.dp))
                SectionBody(
                    d, InfoSection.entries[section],
                    Modifier.weight(1f).fillMaxSize()
                        .focusProperties {
                            enter = { dir ->
                                if (dir == androidx.compose.ui.focus.FocusDirection.Right && firstLine.attached) firstLine.requester
                                else FocusRequester.Default
                            }
                        }
                        .focusGroup(),
                    firstLine,
                )
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}

/** A section's first line, for Right from the sections (only while it's on screen). */
private class FirstLine {
    val requester = FocusRequester()
    var attached = false
}

@Composable
private fun SectionButton(title: String, selected: Boolean, focusRequester: FocusRequester?, onFocus: (() -> Unit)? = null, onClick: () -> Unit) {
    val l = LocalLayout.current
    Focusable(onClick = onClick, onFocus = onFocus, focusRequester = focusRequester, shape = RoundedCornerShape(12.dp), scale = 1.03f, ring = false,
        modifier = if (l.isPhone) Modifier else Modifier.fillMaxWidth()) { focused ->
        Text(
            title,
            color = if (focused) Color.Black else if (selected) VF.Text else VF.TextDim,
            fontSize = l.body, fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1,
            modifier = Modifier.background(if (focused) Color.White else if (selected) VF.GlassStrong else Color.Transparent)
                .padding(horizontal = 16.dp, vertical = 10.dp).then(if (l.isPhone) Modifier else Modifier.fillMaxWidth()),
        )
    }
}

/** One line of a section: focusable, so the remote can move down a long section and it scrolls. */
@Composable
private fun InfoLine(label: String, value: String, focusRequester: FocusRequester? = null) {
    Focusable(onClick = {}, focusRequester = focusRequester, shape = RoundedCornerShape(12.dp), scale = 1.01f, ring = false, modifier = Modifier.fillMaxWidth()) { focused ->
        Box(Modifier.fillMaxWidth().background(if (focused) Color.White else VF.Glass).padding(horizontal = 16.dp, vertical = 10.dp)) {
            Fact(label, value, focused = focused)
        }
    }
}

@Composable
private fun SectionBody(d: Details, s: InfoSection, modifier: Modifier, firstLine: FirstLine? = null) {
    val graph = LocalContext.current.graph
    val l = LocalLayout.current
    val lines: List<Pair<String, String>> = when (s) {
        InfoSection.OVERVIEW -> overviewLines(d)
        InfoSection.RELEASE -> releaseLines(d)
        InfoSection.PEOPLE -> peopleLines(d)
        InfoSection.PRODUCTION -> productionLines(d)
        InfoSection.RATINGS -> ratingLines(d, graph)
        InfoSection.YOURS -> yourLines(d, graph)
        InfoSection.LINKS -> linkLines(d)
    }
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = l.safeV + 24.dp)) {
        if (lines.isEmpty()) item { Text("Nothing on TMDb for this yet.", color = VF.TextDim, fontSize = l.body) }
        itemsIndexed(lines) { i, (label, value) ->
            val fr = if (i == 0 && firstLine != null) firstLine.requester else null
            if (fr != null) androidx.compose.runtime.DisposableEffect(firstLine) {
                firstLine!!.attached = true
                onDispose { firstLine.attached = false }
            }
            Box(Modifier.widthIn(max = 980.dp)) { InfoLine(label, value, fr) }
        }
    }
}

private fun overviewLines(d: Details): List<Pair<String, String>> {
    val i = d.info
    val movie = d.item.type == MediaType.MOVIE
    return listOfNotNull(
        d.originalTitle.takeIf { it.isNotBlank() && !it.equals(d.item.title, true) }?.let { "Original title" to it },
    ) + detailsFacts(d) + listOfNotNull(
        i.spokenLanguages.takeIf { it.size > 1 }?.let { "Spoken languages" to it.joinToString(", ") },
        d.genres.takeIf { it.isNotEmpty() }?.let { "Genres" to it.joinToString(", ") },
        if (!movie && i.seasons > 0) "Seasons and episodes" to "${i.seasons} season" + (if (i.seasons == 1) "" else "s") + " · ${i.episodes} episodes" else null,
        i.showType.takeIf { !movie && it.isNotBlank() }?.let { "Type" to it },
        i.lastAirDate.takeIf { !movie && it.isNotBlank() }?.let { "Last aired" to infoDate(it) },
        d.nextAiring?.let { "Next episode" to "S${it.season} E${it.episode}" + (it.airDate.takeIf { t -> t.isNotBlank() }?.let { t -> " · " + infoDate(t) } ?: "") },
        d.tagline.takeIf { it.isNotBlank() }?.let { "Tagline" to it },
        d.item.overview.takeIf { it.isNotBlank() }?.let { "Plot" to it },
    )
}

private fun releaseLines(d: Details): List<Pair<String, String>> =
    d.info.releases.map { r ->
        val label = r.country
        val value = listOf(
            r.date.takeIf { it.isNotBlank() }?.let { infoDate(it) },
            r.kind.takeIf { d.item.type == MediaType.MOVIE },
            r.rating.takeIf { it.isNotBlank() }?.let { "rated $it" },
            r.note.takeIf { it.isNotBlank() },
        ).filterNotNull().joinToString(" · ")
        label to value
    }.filter { it.second.isNotBlank() } + d.info.otherTitles.takeIf { it.isNotEmpty() }?.let { listOf("Also known as" to it.joinToString("\n")) }.orEmpty()

private fun peopleLines(d: Details): List<Pair<String, String>> =
    listOfNotNull(
        d.info.createdBy.takeIf { it.isNotEmpty() }?.let { "Created by" to it.joinToString(", ") },
        d.cast.takeIf { it.isNotEmpty() }?.let { c -> "Cast" to c.joinToString("\n") { m -> if (m.character.isNotBlank()) "${m.name} as ${m.character}" else m.name } },
    ) + d.info.crew.map { it.job to it.names.joinToString(", ") }

private fun productionLines(d: Details): List<Pair<String, String>> {
    val i = d.info
    return listOfNotNull(
        i.studios.takeIf { it.isNotEmpty() }?.let { "Studios" to it.joinToString(", ") },
        i.networks.takeIf { it.isNotEmpty() }?.let { "Networks" to it.joinToString(", ") },
        i.productionCountries.takeIf { it.isNotEmpty() }?.let { "Production countries" to it.joinToString(", ") },
        i.budget.takeIf { it > 0 }?.let { "Budget" to money(it) },
        i.revenue.takeIf { it > 0 }?.let { "Box office" to money(it) },
        i.collection.takeIf { it.isNotBlank() }?.let { "Collection" to it },
        i.keywords.takeIf { it.isNotEmpty() }?.let { "Keywords" to it.joinToString(", ") },
    )
}

private fun ratingLines(d: Details, graph: com.adamsbuilds.valflix.AppGraph): List<Pair<String, String>> {
    val i = d.info
    return listOfNotNull(
        i.voteAverage.takeIf { it > 0 }?.let { "TMDb" to String.format(Locale.US, "%.1f", it) + " from " + String.format(Locale.US, "%,d", i.voteCount) + " votes" },
    ) + (InfoRatings.cached(d.item.type, d.item.id) ?: emptyList()).filter { it.source != "tmdb" }.map { it.label to it.text } +
        listOfNotNull(if (!graph.mdblist.linked) "More ratings" to "Link MDBList in Settings for IMDb, Rotten Tomatoes, Metacritic, Letterboxd and Trakt" else null)
}

private fun yourLines(d: Details, graph: com.adamsbuilds.valflix.AppGraph): List<Pair<String, String>> {
    val item = d.item
    val provider = graph.providers.current
    val watched = if (item.type == MediaType.MOVIE) {
        val m = graph.watch.movie(item.id)
        when { m.watched -> "Watched"; m.progress != null -> "Part watched (${(m.progress * 100).toInt()}%)"; else -> "Not watched yet" }
    } else {
        val eps = graph.watch.watchedEpisodes(item.id).count { !it.startsWith("0:") }
        when { graph.watch.show(item.id).watched -> "All aired episodes watched"; eps > 0 -> "$eps episode" + (if (eps == 1) "" else "s") + " watched"; else -> "Not started" }
    }
    return listOfNotNull(
        "Watched" to "$watched · ${provider.name}",
        "Favorite" to if (graph.favorites.has(item.type, item.id)) "In your favorites" else "Not a favorite",
        "In your cloud" to if (graph.sources.cloud.version >= 0 && graph.sources.cloud.has(item)) "Yes" else "No",
        if (graph.servers.any) "On your servers" to (if (graph.servers.version >= 0) graph.servers.where(item) else emptyList()).joinToString().ifBlank { "No" } else null,
    )
}

private fun linkLines(d: Details): List<Pair<String, String>> {
    val i = d.info
    val path = if (d.item.type == MediaType.MOVIE) "movie" else "tv"
    return listOfNotNull(
        "TMDb" to "themoviedb.org/$path/${d.item.id}",
        i.imdbId.takeIf { it.isNotBlank() }?.let { "IMDb" to "imdb.com/title/$it" },
        i.tvdbId.takeIf { it.isNotBlank() }?.let { "TheTVDB" to "thetvdb.com/?id=$it" },
        i.wikidataId.takeIf { it.isNotBlank() }?.let { "Wikidata" to "wikidata.org/wiki/$it" },
        i.homepage.takeIf { it.isNotBlank() }?.let { "Official site" to it.removePrefix("https://").removePrefix("http://").trimEnd('/') },
    )
}

/** MDBList ratings for the Info page, kept for the run once the title's page has read them. */
object InfoRatings {
    private val seen = java.util.concurrent.ConcurrentHashMap<String, List<com.adamsbuilds.valflix.accounts.Rating>>()
    fun put(type: MediaType, id: Int, r: List<com.adamsbuilds.valflix.accounts.Rating>) { if (r.isNotEmpty()) seen["${type.path}:$id"] = r }
    fun cached(type: MediaType, id: Int): List<com.adamsbuilds.valflix.accounts.Rating>? = seen["${type.path}:$id"]
}
