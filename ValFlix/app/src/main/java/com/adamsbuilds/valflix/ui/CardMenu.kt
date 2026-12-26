package com.adamsbuilds.valflix.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.accounts.ListService
import com.adamsbuilds.valflix.accounts.WatchlistAsList
import com.adamsbuilds.valflix.accounts.WATCHLIST_ID
import com.adamsbuilds.valflix.accounts.NextUp
import com.adamsbuilds.valflix.accounts.TraktList
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)

/**
 * Where a card sits, so its hold-OK menu can offer what fits there: "Remove from list" inside one
 * of your own lists, "Go to show/movie" on cards that skip the details page.
 */
data class CardContext(
    val list: TraktList? = null,
    val direct: Boolean = false,
    val cloud: String? = null,
    /** The row the card is in, so its menu can offer Expand this row. */
    val row: ExpandedRows.Row? = null,
)

/** Rows opened as a grid (Expand this row): the row's cards so far, and how it loads more. */
object ExpandedRows {
    class Row(val title: String, val items: () -> List<MediaItem>, val feed: RowFeed?, val direct: Boolean, val cloud: String?, val sortKey: String? = null)

    private val open = java.util.concurrent.ConcurrentHashMap<String, Row>()

    fun put(row: Row): String = "${row.title}#${System.nanoTime()}".also { key ->
        if (open.size > 8) open.keys.firstOrNull()?.let { open.remove(it) }
        open[key] = row
    }

    fun get(key: String): Row? = open[key]
}

val LocalCardContext = compositionLocalOf { CardContext() }

/** The hold-OK menu for any card: which card (or season, or list tile) it was opened on. */
object CardMenu {
    data class Target(
        val item: MediaItem,
        val episode: Episode? = null,
        /** A whole season of the show (the season row on a show page). */
        val season: Int? = null,
        val context: CardContext = CardContext(),
    )

    var target by mutableStateOf<Target?>(null)
        private set

    /** A list tile (a Trakt list as a card). */
    var list by mutableStateOf<TraktList?>(null)
        private set

    fun open(item: MediaItem, episode: Episode? = null, context: CardContext = CardContext()) { target = Target(item, episode, context = context) }
    fun openSeason(item: MediaItem, season: Int) { target = Target(item, season = season) }
    fun openList(list: TraktList) { this.list = list }
    fun close() { target = null; list = null }
}

/**
 * What's on each of your lists this session, so "Add to list…" can tick the ones a title is already on
 * without asking Trakt for every list each time. Changes made here keep it up to date.
 */
object ListMembership {
    private val items = HashMap<String, MutableSet<Pair<MediaType, Int>>>()
    private fun key(l: TraktList) = l.service + ":" + l.user + "/" + l.id

    suspend fun of(service: ListService, l: TraktList): Set<Pair<MediaType, Int>> =
        items[key(l)] ?: service.listItems(l.user, l.id).toMutableSet().also { items[key(l)] = it }

    fun added(l: TraktList, ref: Pair<MediaType, Int>) { items[key(l)]?.add(ref) }
    fun removed(l: TraktList, ref: Pair<MediaType, Int>) { items[key(l)]?.remove(ref) }
    fun forget(l: TraktList) { items.remove(key(l)) }
    /** A service's watchlist changed outside "Add to list…". */
    fun forgetWatchlist(serviceId: String) { items.keys.removeAll { it.startsWith("$serviceId:") && it.endsWith("/$WATCHLIST_ID") } }
}

/** Where a list opens as a grid: "trakt:<owner>/<id>" for Trakt, "list:<service>:<id>" for the others. */
fun listPath(list: TraktList): String =
    if (list.service == "trakt") "trakt:${list.user}/${list.id}" else "list:${list.service}:${list.id}"

/** A list's title on its grid page: "Name · owner" when someone else's. */
fun listTitle(list: TraktList): String = if (list.userName.isNotBlank()) "${list.name} · ${list.userName}" else list.name


/** What "Add to list…" offers, service by service: its watchlist first, then its lists. */
fun AppGraph.listTargets(): List<ListService> = providers.linkedServices().flatMap { t ->
    listOfNotNull<ListService>(
        if (t.hasWatchlist) WatchlistAsList(t) else null,
        listServices().firstOrNull { it.id == t.id },
    )
}

/** "S2 E4" on a personal-row card -> (2, 4). */
private fun episodeFromLabel(label: String): Pair<Int, Int>? =
    Regex("""S(\d+)\s*E(\d+)""").find(label)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

/** The episode Play would start (the shared next-episode check): in progress, next aired, or S1 E1 to rewatch. */
suspend fun nextEpisode(graph: AppGraph, d: Details): Episode? = NextUp.plan(graph, d).episode

/** The episode a card is about, if any: an episode card, or a "S2 E4" card in a personal row. */
fun episodeOfCard(item: MediaItem): Pair<Int, Int>? = if (item.type == MediaType.TV) episodeFromLabel(item.subtitle) else null

/**
 * After a change from a long-press menu: that one title's check marks update straight away (its own
 * episodes for a show, the watched movies for a movie), and the full re-read of watched lists and
 * personal rows happens once, 5 seconds after the last change. Clearing ten cards in a row is one
 * refresh, not ten (ten full re-reads in a minute is what got a big Trakt account blocked).
 */
private fun refreshAfterChange(graph: AppGraph, type: MediaType, id: Int) {
    background.launch {
        if (type == MediaType.TV) runCatching {
            val imdb = graph.tmdb.details(MediaType.TV, id)?.imdbId
            graph.watch.loadShow(id, imdb, force = true)
        } else runCatching { graph.watch.refreshMovies() }
    }
    AfterChanges.touch(graph)
}

/** Long-press changes, gathered into one quiet refresh 5 seconds after the last one. */
private object AfterChanges {
    private var pending: kotlinx.coroutines.Job? = null

    fun touch(graph: AppGraph) {
        pending?.cancel()
        pending = background.launch {
            kotlinx.coroutines.delay(5_000)
            runCatching { graph.watch.refresh(force = true) }
            Rows.invalidatePersonal()
        }
    }
}

/** Has this episode aired (or has no date, so we can't tell)? */
private fun aired(ep: Episode): Boolean = ep.airDate.isBlank() || ep.airDate <= java.time.LocalDate.now().toString()

@Composable
fun CardMenuHost() {
    CardMenu.list?.let { ListTileMenu(it); return }
    val t = CardMenu.target ?: return
    if (t.season != null) { SeasonMenu(t.item, t.season); return }
    var removeCloud by remember(t) { mutableStateOf(false) }
    if (removeCloud && t.context.cloud != null) { RemoveFromCloudDialog(t.item, t.context.cloud); return }
    // A cloud file that isn't matched to a title can be played or removed.
    if (t.item.id < 0) { CloudFileMenu(t.item, onRemove = { removeCloud = true }); return }
    var addToList by remember(t) { mutableStateOf(false) }
    var rate by remember(t) { mutableStateOf(false) }
    var addCloud by remember(t) { mutableStateOf(false) }
    var sortBy by remember(t) { mutableStateOf(false) }
    if (sortBy) { t.context.row?.let { r -> r.sortKey?.let { SortByDialog(it, r.title) } }; return }
    if (addToList) { AddToListDialog(t.item, onDone = { CardMenu.close() }); return }
    if (rate) { RateDialog(t.item); return }
    if (addCloud) { AddToCloudDialog(t); return }
    TitleMenu(t, onAddToList = { addToList = true }, onRate = { rate = true }, onAddCloud = { addCloud = true }, onRemoveCloud = { removeCloud = true }, onSortBy = { sortBy = true })
}

/** Sort By: the order of one row (watchlists, lists, collections, favorites, clouds), remembered for that row. */
@Composable
private fun SortByDialog(rowKey: String, rowTitle: String) {
    val graph = LocalContext.current.graph
    val l = LocalLayout.current
    val firstFocus = remember { FocusRequester() }
    val current = Rows.sortOf(graph.prefs, rowKey)
    VfDialog(onDismiss = { CardMenu.close() }) {
        Text("Sort By", color = VF.Text, fontSize = l.pageTitle * 0.75f, fontWeight = FontWeight.Bold)
        Text(rowTitle, color = VF.TextDim, fontSize = l.meta, maxLines = 1)
        Spacer(Modifier.height(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Rows.sortOptions(rowKey).forEachIndexed { i, (mode, label) ->
                PillButton(
                    (if (mode == current) "✓  " else "") + label,
                    focusRequester = if (i == 0) firstFocus else null,
                    primary = mode == current,
                    onClick = { CardMenu.close(); Rows.setSort(graph.prefs, rowKey, mode) },
                )
            }
        }
        RequestFocusOnce(firstFocus)
    }
}

@Composable
private fun CloudFileMenu(item: MediaItem, onRemove: () -> Unit) {
    val nav = LocalNav.current
    val l = LocalLayout.current
    val firstFocus = remember { FocusRequester() }
    VfDialog(onDismiss = { CardMenu.close() }) {
        Text(item.title, color = VF.Text, fontSize = l.pageTitle * 0.7f, fontWeight = FontWeight.Bold, maxLines = 3)
        Text(item.subtitle, color = VF.TextDim, fontSize = l.meta)
        Spacer(Modifier.height(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton("Play", focusRequester = firstFocus, primary = true, onClick = { CardMenu.close(); nav.open(item) })
            PillButton("Remove from ${item.subtitle.ifBlank { "cloud" }}", onClick = onRemove)
        }
        RequestFocusOnce(firstFocus)
    }
}

/** Remove from cloud (a card in a Library cloud row): deletes it from that debrid account, asking which copy when there are several. */
@Composable
private fun RemoveFromCloudDialog(item: MediaItem, debrid: String) {
    val context = LocalContext.current
    val graph = context.graph
    val cloud = graph.sources.cloud
    val d = cloud.service(debrid) ?: run { CardMenu.close(); return }
    // As it was when this opened: a cloud read meanwhile mustn't change what's being confirmed.
    val copies = remember(item, debrid) { cloud.copies(debrid, item) }
    var picked by remember(item, debrid) { mutableStateOf(copies.takeIf { it.size < 2 }) }
    val chosen = picked
    if (chosen == null) { PickCopyDialog(item, d.name, copies, onPick = { picked = it }); return }
    val name = chosen.singleOrNull()?.takeIf { copies.size > 1 }?.name ?: item.title
    ConfirmDialog(
        title = "Remove from ${d.name} cloud?",
        message = "\"$name\" will be deleted from your ${d.name} account" + when {
            chosen.size > 1 -> " (all ${chosen.size} copies)."
            item.id > 0 -> " (every file in it)."
            else -> "."
        },
        confirm = if (chosen.size > 1) "Remove all" else "Remove",
        onConfirm = {
            CardMenu.close()
            background.launch {
                val ok = cloud.remove(d, chosen)
                UiCache.clear()
                Toast.makeText(context, if (ok) "Removed from your ${d.name} cloud" else "${d.name} didn't remove it. Try again later.", Toast.LENGTH_LONG).show()
            }
        },
        onDismiss = { CardMenu.close() },
    )
}

/** Which copy of a title to remove: each by its name in the cloud, with how many videos and how big. */
@Composable
private fun PickCopyDialog(item: MediaItem, debrid: String, copies: List<com.adamsbuilds.valflix.debrid.CloudItem>, onPick: (List<com.adamsbuilds.valflix.debrid.CloudItem>) -> Unit) {
    val l = LocalLayout.current
    val firstFocus = remember { FocusRequester() }
    VfDialog(onDismiss = { CardMenu.close() }) {
        Text("Remove which copy?", color = VF.Text, fontSize = l.pageTitle * 0.75f, fontWeight = FontWeight.Bold)
        Text("${item.title}: ${copies.size} copies in your $debrid cloud", color = VF.TextDim, fontSize = l.meta, maxLines = 2)
        Spacer(Modifier.height(14.dp))
        Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()).padding(6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            copies.forEachIndexed { i, c ->
                Focusable(onClick = { onPick(listOf(c)) }, focusRequester = if (i == 0) firstFocus else null, shape = RoundedCornerShape(12.dp), scale = 1.02f, ring = false) { focused ->
                    Column(Modifier.fillMaxWidth().background(if (focused) Color.White else Color.White.copy(alpha = 0.14f)).padding(horizontal = 16.dp, vertical = 9.dp)) {
                        Text(c.name, color = if (focused) Color.Black else VF.Text, fontSize = l.button, fontWeight = FontWeight.SemiBold, maxLines = 2)
                        if (c.summary.isNotBlank()) Text(c.summary, color = if (focused) Color.DarkGray else VF.TextDim, fontSize = l.small, maxLines = 1)
                    }
                }
            }
            PillButton("Remove all ${copies.size}", onClick = { onPick(copies) })
            PillButton("Cancel", onClick = { CardMenu.close() })
        }
        RequestFocusOnce(firstFocus)
    }
}

/**
 * Add to debrid cloud: searches as the sources page does, takes the best cached source that really is
 * this title (name and year checked; a show's season pack when there's one of the same quality; with
 * Autoplay on, the best one Autoplay would play), then
 * asks which cloud to put it in when more than one debrid has it (your top service first).
 */
@Composable
private fun AddToCloudDialog(t: CardMenu.Target) {
    val context = LocalContext.current
    val graph = context.graph
    val l = LocalLayout.current
    val item = t.item
    var message by remember { mutableStateOf<String?>(null) }
    var pick by remember { mutableStateOf<com.adamsbuilds.valflix.scrape.Source?>(null) }
    var choices by remember { mutableStateOf<List<com.adamsbuilds.valflix.debrid.DebridService>>(emptyList()) }
    var busy by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf<com.adamsbuilds.valflix.scrape.ScrapeQuery?>(null) }
    val firstFocus = remember { FocusRequester() }
    fun keep(d: com.adamsbuilds.valflix.debrid.DebridService, s: com.adamsbuilds.valflix.scrape.Source) {
        busy = true
        background.launch {
            val ok = graph.sources.cloud.keep(d, s, q = query)
            UiCache.clear()
            Toast.makeText(context, if (ok) "Added to your ${d.name} cloud: ${s.name.take(80)}" else cloudRefusal(d), Toast.LENGTH_LONG).show()
            CardMenu.close()
        }
    }
    LaunchedEffect(item.id) {
        val details = runCatching { graph.tmdb.details(item.type, item.id) }.getOrNull()
        if (details == null) { message = "Couldn't load this title."; busy = false; return@LaunchedEffect }
        val epNumbers = t.episode?.let { it.season to it.number } ?: episodeOfCard(item)
        val ep = when {
            item.type == MediaType.MOVIE -> null
            epNumbers != null -> t.episode ?: graph.tmdb.season(item.id, epNumbers.first).firstOrNull { it.number == epNumbers.second }
            else -> nextEpisode(graph, details)
        }
        if (item.type == MediaType.TV && ep == null) { message = "Couldn't find the next episode."; busy = false; return@LaunchedEffect }
        val q = com.adamsbuilds.valflix.player.scrapeQueryFor(details, ep)
        query = q
        val active = graph.sources.cloud.active()
        val found = runCatching { graph.sources.find(q) }.getOrNull()
        if (found == null) { message = "The search didn't work. Try again."; busy = false; return@LaunchedEffect }
        // Only sources whose name is this title (and year, for a movie): scrapers sometimes list another one.
        val matching = found.sources.filter { s ->
            s.cloud == null && s.cachedOn.any { id -> active.any { it.id == id } } && com.adamsbuilds.valflix.scrape.NameSearch.releaseMatch(s.name, q) != null
        }
        // With Autoplay on, only a source Autoplay would pick (its quality, size and language limits): what's
        // in your cloud is then what plays, instead of a copy Autoplay passes over for another.
        val autoplay = graph.prefs.autoplay
        // Autoplay's size limit goes by the episode's own size; a pack that can't be told is left out if its stated size is over.
        val candidates = if (autoplay) graph.sources.learnSizes(matching, q).filter { graph.sources.fitsAutoplay(it, q) && graph.sources.sizeToCheck(it, q) == 0.0 } else matching
        val best = candidates.firstOrNull()
        if (best == null) {
            message = if (autoplay && matching.isNotEmpty()) "Nothing cached fits your Autoplay limits (quality, size, language), so nothing was added. " +
                "Pick one yourself from the title's sources if you'd like."
            else "Nothing cached on your cloud debrids that's clearly this title."
            busy = false
            return@LaunchedEffect
        }
        val chosen = if (ep == null) candidates.firstOrNull { it.pack.isEmpty() } ?: best else candidates.firstOrNull { it.pack.isNotEmpty() && it.quality == best.quality } ?: best
        val order = graph.prefs.servicePriority
        val ds = active.filter { it.id in chosen.cachedOn }.sortedBy { order.indexOf(it.id).let { i -> if (i < 0) 99 else i } }
        pick = chosen
        choices = ds
        busy = false
        if (ds.size == 1) keep(ds[0], chosen)
    }
    VfDialog(onDismiss = { CardMenu.close() }) {
        Text("Add to debrid cloud", color = VF.Text, fontSize = l.pageTitle * 0.75f, fontWeight = FontWeight.Bold)
        Text(item.title, color = VF.TextDim, fontSize = l.meta, maxLines = 2)
        Spacer(Modifier.height(14.dp))
        val p = pick
        when {
            message != null -> {
                Text(message!!, color = VF.Text, fontSize = l.body)
                Spacer(Modifier.height(14.dp))
                PillButton("OK", focusRequester = firstFocus, primary = true, onClick = { CardMenu.close() })
                RequestFocusOnce(firstFocus)
            }
            busy || p == null || choices.size < 2 -> Loading(label = if (p == null) "Looking for the best source…" else "Adding it…")
            else -> {
                Text(p.name, color = VF.Text, fontSize = l.small, maxLines = 2)
                Spacer(Modifier.height(6.dp))
                Text("Which cloud should it go in?", color = VF.TextDim, fontSize = l.meta)
                Spacer(Modifier.height(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    choices.forEachIndexed { i, d ->
                        PillButton(d.name, focusRequester = if (i == 0) firstFocus else null, primary = i == 0, onClick = { keep(d, p) })
                    }
                }
                RequestFocusOnce(firstFocus)
            }
        }
    }
}

/** Where ratings go: your watch provider if it takes ratings, otherwise every linked service that does. */
private fun AppGraph.raters(): List<com.adamsbuilds.valflix.accounts.Rater> {
    val linked = providers.linkedServices().filterIsInstance<com.adamsbuilds.valflix.accounts.Rater>()
    val main = providers.current
    return if (main is com.adamsbuilds.valflix.accounts.Rater && main.linked) listOf(main) else linked
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun RateDialog(item: MediaItem) {
    val context = LocalContext.current
    val graph = context.graph
    val l = LocalLayout.current
    val scope = rememberCoroutineScope()
    val raters = remember { graph.raters() }
    val firstFocus = remember { FocusRequester() }
    fun send(rating: Int?) {
        scope.launch {
            val results = raters.map { it.name to runCatching { it.rate(item.type, item.id, rating) }.getOrDefault(false) }
            val ok = results.filter { it.second }.map { it.first }
            val no = results.filter { !it.second }.map { it.first }
            com.adamsbuilds.valflix.core.AppLog.i("rate", "${item.title}: ${rating ?: "removed"} -> " + results.joinToString { "${it.first} ${if (it.second) "saved" else "refused"}" })
            Toast.makeText(
                context,
                when {
                    no.isEmpty() -> if (rating == null) "Rating removed on ${ok.joinToString(" and ")}" else "Rated $rating/10 on ${ok.joinToString(" and ")}"
                    ok.isEmpty() -> "${no.joinToString(" and ")} didn't take the rating"
                    else -> "Saved on ${ok.joinToString(" and ")}, but ${no.joinToString(" and ")} didn't take it"
                },
                Toast.LENGTH_LONG,
            ).show()
            CardMenu.close()
        }
    }
    VfDialog(onDismiss = { CardMenu.close() }) {
        Text("Rate ${item.title}", color = VF.Text, fontSize = l.pageTitle * 0.75f, fontWeight = FontWeight.Bold, maxLines = 2)
        Text("On " + raters.joinToString(" and ") { it.name }, color = VF.TextDim, fontSize = l.meta)
        Spacer(Modifier.height(16.dp))
        androidx.compose.foundation.layout.FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.widthIn(max = 520.dp),
        ) {
            (10 downTo 1).forEach { n ->
                PillButton("$n", focusRequester = if (n == 10) firstFocus else null, onClick = { send(n) })
            }
        }
        Spacer(Modifier.height(12.dp))
        PillButton("Remove rating", onClick = { send(null) })
        RequestFocusOnce(firstFocus)
    }
}

@Composable
private fun TitleMenu(t: CardMenu.Target, onAddToList: () -> Unit, onRate: () -> Unit, onAddCloud: () -> Unit, onRemoveCloud: () -> Unit, onSortBy: () -> Unit = {}) {
    val context = LocalContext.current
    val graph = context.graph
    val nav = LocalNav.current
    val l = LocalLayout.current
    val scope = rememberCoroutineScope()
    val item = t.item
    val epNumbers = t.episode?.let { it.season to it.number } ?: episodeOfCard(item)
    val mark = when {
        item.type == MediaType.MOVIE -> graph.watch.movie(item.id)
        epNumbers != null -> graph.watch.episode(item.id, epNumbers.first, epNumbers.second)
        else -> null
    }
    // The watchlist button is the watch provider's (other services' watchlists are under Add to list…).
    val provider = graph.providers.current
    var onWatchlist by remember(item.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(item.id) {
        if (provider.hasWatchlist) onWatchlist = runCatching { provider.inWatchlist(item.type, item.id) }.getOrNull()
    }
    val firstFocus = remember { FocusRequester() }
    val what = when {
        epNumbers != null -> "S${epNumbers.first} E${epNumbers.second}"
        item.type == MediaType.TV -> "show"
        else -> "movie"
    }
    val sync = graph.providers
    // A show card: the episode Play would start, named on its own button.
    var nextUp by remember(item.id) { mutableStateOf<Pair<Details, Episode>?>(null) }
    LaunchedEffect(item.id) {
        if (item.type == MediaType.TV && epNumbers == null) {
            val d = runCatching { graph.tmdb.details(item.type, item.id) }.getOrNull() ?: return@LaunchedEffect
            val plan = runCatching { NextUp.plan(graph, d) }.getOrNull() ?: return@LaunchedEffect
            if (!plan.rewatch) plan.episode?.let { nextUp = d to it }
        }
    }
    // Loads the title (and the episode a card is about, or the next one) for the play buttons.
    suspend fun titleAndEpisode(): Pair<Details, Episode?>? {
        val details = runCatching { graph.tmdb.details(item.type, item.id) }.getOrNull()
        if (details == null) { Toast.makeText(context, "Couldn't load this title.", Toast.LENGTH_SHORT).show(); return null }
        val ep = when {
            item.type == MediaType.MOVIE -> null
            epNumbers != null -> t.episode ?: graph.tmdb.season(item.id, epNumbers.first).firstOrNull { it.number == epNumbers.second }
            else -> nextEpisode(graph, details)
        }
        if (item.type == MediaType.TV && ep == null) { Toast.makeText(context, "Couldn't find the next episode.", Toast.LENGTH_SHORT).show(); return null }
        return details to ep
    }

    fun done(message: String) {
        Toast.makeText(context, message, if (message.length > 40) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        CardMenu.close()
        refreshAfterChange(graph, item.type, item.id)
    }
    fun meta() = listOf(item.type.path, item.id.toString(), item.title, item.backdropPath ?: "", item.posterPath ?: "").joinToString("|")

    VfDialog(onDismiss = { CardMenu.close() }) {
        Text(item.title, color = VF.Text, fontSize = l.pageTitle * 0.8f, fontWeight = FontWeight.Bold, maxLines = 2)
        if (epNumbers != null) Text(what, color = VF.TextDim, fontSize = l.meta)
        Spacer(Modifier.height(16.dp))
        MenuScroll(maxHeight = l.screenH * 0.7f, modifier = Modifier.widthIn(min = 300.dp)) {
            PillButton(if (epNumbers != null) "Choose source for $what" else "Choose source", focusRequester = firstFocus, primary = true, onClick = {
                scope.launch {
                    val details = runCatching { graph.tmdb.details(item.type, item.id) }.getOrNull()
                    if (details == null) { Toast.makeText(context, "Couldn't load this title.", Toast.LENGTH_SHORT).show(); return@launch }
                    val ep = when {
                        item.type == MediaType.MOVIE -> null
                        epNumbers != null -> t.episode ?: graph.tmdb.season(item.id, epNumbers.first).firstOrNull { it.number == epNumbers.second }
                        else -> nextEpisode(graph, details)
                    }
                    if (item.type == MediaType.TV && ep == null) { Toast.makeText(context, "Couldn't find the next episode.", Toast.LENGTH_SHORT).show(); return@launch }
                    CardMenu.close()
                    nav.push(Screen.Sources(details, ep, choose = true))
                }
            })
            // Something part-watched: start it over.
            val p = mark?.progress
            if (p != null && p > 0f && p < 0.92f) PillButton("Play from beginning", onClick = {
                scope.launch {
                    val (details, ep) = titleAndEpisode() ?: return@launch
                    CardMenu.close()
                    nav.push(Screen.Sources(details, ep, startOver = true))
                }
            })
            nextUp?.let { (details, ep) ->
                PillButton("Play S${ep.season} E${ep.number}" + if (ep.name.isNotBlank()) " · ${ep.name}" else "", onClick = {
                    CardMenu.close()
                    nav.push(Screen.Sources(details, ep))
                })
            }
            PillButton("Choose source (show everything)", onClick = {
                scope.launch {
                    val (details, ep) = titleAndEpisode() ?: return@launch
                    CardMenu.close()
                    nav.push(Screen.Sources(details, ep, choose = true, everything = true))
                }
            })
            // See the whole row at once, as a grid.
            t.context.row?.let { row ->
                PillButton("Expand this row", onClick = {
                    CardMenu.close()
                    nav.push(Screen.RowGrid(ExpandedRows.put(row)))
                })
                // Watchlists, lists, collections, favorites and clouds can be put in another order.
                if (row.sortKey != null) PillButton("Sort By", onClick = onSortBy)
            }
            // Cards that skip the details page still get there from here.
            if (t.context.direct || (t.context.cloud != null && item.id > 0 && item.type == MediaType.MOVIE)) PillButton(if (item.type == MediaType.TV) "Go to show" else "Go to movie", onClick = {
                CardMenu.close()
                nav.open(item)
            })
            if (mark != null) {
                val key = graph.prefs.progressKey(item.id, epNumbers?.first, epNumbers?.second)
                if (!mark.watched) PillButton("Mark $what as watched", onClick = {
                    graph.prefs.saveProgress(key, 1, 1, meta())
                    scope.launch {
                        val ok = sync.markWatched(item.type, item.id, epNumbers?.first, epNumbers?.second)
                        // Any paused spot goes too, or the card keeps its progress bar and the service's site keeps
                        // it in Continue Watching. Always: one too small to show here can still be there.
                        sync.clearPlayback(item.type, item.id, epNumbers?.first, epNumbers?.second)
                        done(sync.outcome(ok, "Marked as watched"))
                    }
                }) else PillButton("Mark $what as unwatched", onClick = {
                    graph.prefs.clearProgress(key)
                    scope.launch {
                        val ok = sync.markUnwatched(item.type, item.id, epNumbers?.first, epNumbers?.second)
                        done(sync.outcome(ok, "Marked as unwatched"))
                    }
                })
            } else {
                // A whole show: every aired episode at once.
                PillButton("Mark show as watched", onClick = {
                    scope.launch {
                        val ok = sync.markWatched(MediaType.TV, item.id)
                        clearPausedEpisodes(graph, item.id, null)
                        done(if (ok) "Every aired episode marked as watched" else if (sync.refusedBy.isNotEmpty()) sync.outcome(false, "Marked as watched") else "Couldn't mark every episode. Try again")
                    }
                })
                PillButton("Mark show as unwatched", onClick = {
                    graph.prefs.allProgress().filter { it.key.startsWith("e:${item.id}:") }.forEach { graph.prefs.clearProgress(it.key) }
                    scope.launch {
                        val ok = sync.markUnwatched(MediaType.TV, item.id)
                        done(sync.outcome(ok, "Marked as unwatched"))
                    }
                })
            }
            PillButton("Clear progress", onClick = {
                val prefix = if (item.type == MediaType.MOVIE) "m:${item.id}" else if (epNumbers != null) "e:${item.id}:${epNumbers.first}:${epNumbers.second}" else "e:${item.id}:"
                graph.prefs.allProgress().filter { it.key == prefix || (epNumbers == null && it.key.startsWith(prefix)) }
                    .forEach { graph.prefs.clearProgress(it.key) }
                scope.launch {
                    sync.clearPlayback(item.type, item.id, epNumbers?.first, epNumbers?.second)
                    done("Progress cleared")
                }
            })
            // Continue Watching, Next Episode, Movies in Progress: Drop takes it out of them (and marks it
            // dropped on the watch provider where it can) until it's played again.
            // The menu closes at once and the answer comes as a toast: run outside the menu, so closing it (or
            // the row reloading under it) doesn't cut the request off.
            if (t.context.direct && item.id > 0) PillButton(if (item.type == MediaType.MOVIE) "Drop movie" else "Drop show", onClick = {
                CardMenu.close()
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main).launch {
                    val sent = graph.providers.drops.drop(provider, item.type, item.id)
                    UiCache.clear()
                    done(when (sent) {
                        true -> "${item.title} dropped on ${provider.name}. Play it again to bring it back"
                        false -> "${item.title} dropped here, but ${provider.name} didn't take it. Play it again to bring it back"
                        null -> "${item.title} dropped. Play it again to bring it back"
                    })
                }
            })
            if (provider.hasWatchlist) {
                val on = onWatchlist
                PillButton(
                    when (on) { null -> "Watchlist…"; true -> "Remove from Watchlist"; false -> "Add to Watchlist" },
                    onClick = {
                        if (on != null) scope.launch {
                            val ok = if (on) provider.removeFromWatchlist(item.type, item.id) else provider.addToWatchlist(item.type, item.id)
                            if (ok) { UiCache.clear(); ListMembership.forgetWatchlist(provider.id) }
                            done(if (!ok) "${provider.name} didn't accept that" else if (on) "Removed from your watchlist" else "Added to your watchlist")
                        }
                    },
                )
            }
            // Favorites are this device's own (Library); an episode card favorites its show.
            val fav = graph.favorites.has(item.type, item.id)
            PillButton(if (fav) "Remove from Favorites" else "Add to Favorites", onClick = {
                scope.launch {
                    val now = toggleFavorite(graph, item)
                    Toast.makeText(context, if (now) "Added to your favorites" else "Removed from your favorites", Toast.LENGTH_SHORT).show()
                    CardMenu.close()
                }
            })
            // A movie in a collection (box set): favorite the whole collection (Library › Favorite Collections).
            if (item.type == MediaType.MOVIE && item.id > 0) {
                var col by remember(item.id) { mutableStateOf<Pair<Int, String>?>(null) }
                LaunchedEffect(item.id) {
                    col = runCatching { graph.tmdb.details(MediaType.MOVIE, item.id) }.getOrNull()?.info
                        ?.takeIf { it.collectionId > 0 }?.let { it.collectionId to it.collection }
                }
                col?.let { (cid, cname) ->
                    val favCol = graph.collectionFavorites.has(cid)
                    PillButton(if (favCol) "Remove $cname from Favorite Collections" else "Favorite $cname", onClick = {
                        val now = graph.collectionFavorites.toggle(cid)
                        Rows.invalidateFavorites()
                        Toast.makeText(context, if (now) "Added to Favorite Collections" else "Removed from Favorite Collections", Toast.LENGTH_SHORT).show()
                        CardMenu.close()
                    })
                }
            }
            if (graph.listTargets().isNotEmpty()) {
                // An episode goes on a list as its show.
                PillButton("Add to list…", onClick = onAddToList)
            }
            if (graph.raters().isNotEmpty()) PillButton("Rate…", onClick = onRate)
            PillButton("Play trailer", onClick = {
                // Not the menu's own scope: closing the menu would cancel it before the trailer starts.
                background.launch {
                    val d = runCatching { graph.tmdb.details(item.type, item.id) }.getOrNull()
                    CardMenu.close()
                    if (d == null || d.trailerKeys.isEmpty()) { Toast.makeText(context, "No trailer for this one.", Toast.LENGTH_SHORT).show(); return@launch }
                    if (!com.adamsbuilds.valflix.player.Trailers.play(context, d.trailerKeys, d.item.title, d.item.year)) {
                        Toast.makeText(context, "Couldn't play the trailer: " + (com.adamsbuilds.valflix.player.Trailers.lastError ?: "unknown error"), Toast.LENGTH_LONG).show()
                    }
                }
            })
            PillButton("More like this", onClick = {
                CardMenu.close()
                nav.push(Screen.Grid("More like ${item.title}", "similar:${item.type.path}:${item.id}"))
            })
            // In a Library cloud row: take it out of that cloud. Elsewhere: put the best source (or its pack) in one.
            val inCloud = t.context.cloud?.let { graph.sources.cloud.service(it) }
            if (inCloud != null) PillButton("Remove from ${inCloud.name} cloud", onClick = onRemoveCloud)
            else if (graph.sources.cloud.active().isNotEmpty()) PillButton(
                if (epNumbers != null || item.type == MediaType.MOVIE) "Add to debrid cloud" else "Add next episode's pack to debrid cloud",
                onClick = onAddCloud,
            )
            val key = "${item.type.path}:${item.id}"
            val hidden = key in graph.prefs.hiddenTitles
            PillButton(if (hidden) "Show in rows again" else "Hide from Home", onClick = {
                graph.prefs.hiddenTitles = if (hidden) graph.prefs.hiddenTitles - key else graph.prefs.hiddenTitles + key
                UiCache.clear()
                if (!hidden) Rows.titleHidden()
                Toast.makeText(
                    context,
                    if (hidden) "${item.title} can show in your rows again" else "${item.title} won't show in your rows. Settings › Appearance › Hidden titles brings it back",
                    Toast.LENGTH_LONG,
                ).show()
                CardMenu.close()
            })
            // Inside one of your own lists: take it off.
            val inList = t.context.list
            val service = inList?.let { l0 -> graph.listServices().firstOrNull { it.id == l0.service } }
            if (inList != null && service != null) {
                PillButton("Remove from ${inList.name}", onClick = {
                    scope.launch {
                        val r = service.removeFromList(inList, item.type, item.id)
                        if (r.ok) {
                            ListMembership.removed(inList, item.type to item.id)
                            ListEvents.changed(inList, item.type to item.id)
                        }
                        Toast.makeText(context, if (r.ok) "Removed from ${inList.name}" else r.error ?: "That didn't work", Toast.LENGTH_SHORT).show()
                        CardMenu.close()
                    }
                })
            }
        }
        RequestFocusOnce(firstFocus)
    }
}

/** Tells open list grids and rows that a list's contents changed. */
object ListEvents {
    var version by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    var last: TraktList? = null
        private set
    /** The title just taken off [last], if that's what changed. */
    var removed: Pair<MediaType, Int>? = null
        private set

    fun changed(list: TraktList, removedRef: Pair<MediaType, Int>? = null) {
        last = list
        removed = removedRef
        // Something was added: an open copy of that list would be missing it.
        if (removedRef == null) GridCache.drop(listPath(list))
        UiCache.clearPrefix("p:tl:")
        UiCache.clearPrefix("p:trakt_")
        UiCache.clearPrefix("p:lists:")
        UiCache.clearPrefix("p:svc:")
        UiCache.clearPrefix("mdblist")
        UiCache.clearPrefix("grid:trakt:")
        UiCache.clearPrefix("grid:list:")
        version++
    }
}

/** Your lists with a tick on the ones this title is already on. Picking one adds it, or takes it off if ticked. */
@Composable
private fun AddToListDialog(item: MediaItem, onDone: () -> Unit) {
    val context = LocalContext.current
    val graph = context.graph
    val l = LocalLayout.current
    val scope = rememberCoroutineScope()
    val ref = item.type to item.id
    // Each service's lists, and which already have this title (null = still checking).
    var lists by remember { mutableStateOf<List<Pair<ListService, TraktList>>?>(null) }
    val onList = remember { mutableStateMapOf<String, Boolean>() }
    var busy by remember { mutableStateOf<String?>(null) }
    fun key(lst: TraktList) = lst.service + ":" + lst.user + "/" + lst.id
    LaunchedEffect(item.id) {
        // Left out: a service's watchlist kept as one of its lists (it's offered first already, as "Watchlist"),
        // and read-only lists (smart or synced from elsewhere), which can't take a title.
        val all = graph.listTargets().flatMap { s ->
            runCatching { s.myLists() }.getOrDefault(emptyList())
                .filter { !s.isWatchlist(it) && it.description != "Read-only list" }
                .map { s to it }
        }
        lists = all
        coroutineScope {
            all.map { (s, lst) -> async { onList[key(lst)] = runCatching { ref in ListMembership.of(s, lst) }.getOrDefault(false) } }.awaitAll()
        }
    }
    val firstFocus = remember { FocusRequester() }
    // "New … list": name it, it's made on that service and the title goes straight on it.
    var naming by remember { mutableStateOf<ListService?>(null) }
    val creators = graph.listServices().filter { it.canCreate }
    naming?.let { service ->
        InputDialog(
            title = "New ${service.name} list",
            help = "Name your new ${service.name} list. ${item.title} will be added to it. New lists are private.",
            onDismiss = { naming = null },
            submitLabel = "Create",
            busyLabel = "Creating…",
            placeholder = "List name",
            plain = false,
        ) { name ->
            if (name.isBlank()) return@InputDialog "Type a name for the list"
            val (made, lst) = service.createList(name)
            if (!made.ok || lst == null) return@InputDialog made.error ?: "That didn't work"
            val added = service.addToList(lst, item.type, item.id)
            lists = lists.orEmpty() + (service to lst)
            onList[key(lst)] = added.ok
            ListEvents.changed(lst)
            Rows.invalidatePersonal()
            UiCache.clearPrefix("p:trakt_lists")
            UiCache.clearPrefix("p:lists:")
            UiCache.clearPrefix("mdblist")
            Toast.makeText(
                context,
                if (added.ok) "Made ${lst.name} and added ${item.title}" else "Made ${lst.name}, but adding didn't work: ${added.error ?: ""}",
                Toast.LENGTH_LONG,
            ).show()
            null
        }
        return
    }
    VfDialog(onDismiss = onDone) {
        Text("Add to list", color = VF.Text, fontSize = l.pageTitle * 0.8f, fontWeight = FontWeight.Bold)
        Text(item.title, color = VF.TextDim, fontSize = l.meta, maxLines = 1)
        Spacer(Modifier.height(16.dp))
        val all = lists
        when {
            all == null -> Loading()
            all.isEmpty() -> {
                Text("You don't have any lists yet.", color = VF.TextDim, fontSize = l.body)
                Spacer(Modifier.height(16.dp))
                creators.forEachIndexed { i, svc ->
                    PillButton("+  New ${svc.name} list…", onClick = { naming = svc },
                        focusRequester = if (i == 0) firstFocus else null, primary = i == 0)
                }
            }
            else -> MenuScroll(maxHeight = l.screenH * 0.65f, modifier = Modifier.widthIn(min = 320.dp)) {
                val services = all.map { it.first.name }.distinct()
                all.forEachIndexed { index, (service, lst) ->
                    if (services.size > 1 && (index == 0 || all[index - 1].first.name != service.name)) {
                        Text(service.name, color = VF.TextFaint, fontSize = l.small, fontWeight = FontWeight.Bold)
                    }
                    val k = key(lst)
                    val state = onList[k]
                    val label = when {
                        busy == k -> "Saving…  ${lst.name}"
                        state == null -> lst.name + "  …"
                        state -> "✓  ${lst.name}"
                        else -> lst.name
                    }
                    PillButton(label, focusRequester = if (index == 0) firstFocus else null, onClick = {
                        if (state == null || busy != null) return@PillButton
                        busy = k
                        scope.launch {
                            val r = if (state) service.removeFromList(lst, item.type, item.id) else service.addToList(lst, item.type, item.id)
                            busy = null
                            if (r.ok) {
                                onList[k] = !state
                                if (state) ListMembership.removed(lst, ref) else ListMembership.added(lst, ref)
                                ListEvents.changed(lst, if (state) ref else null)
                                Toast.makeText(context, if (state) "Removed from ${lst.name}" else "Added to ${lst.name}", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, r.error ?: "That didn't work", Toast.LENGTH_LONG).show()
                            }
                        }
                    })
                }
                creators.forEach { svc -> PillButton("+  New ${svc.name} list…", onClick = { naming = svc }) }
            }
        }
        RequestFocusOnce(firstFocus, key = lists == null)
    }
}

/** Hold OK on a season: mark every aired episode in it watched or unwatched. */
@Composable
private fun SeasonMenu(item: MediaItem, season: Int) {
    val context = LocalContext.current
    val graph = context.graph
    val l = LocalLayout.current
    val scope = rememberCoroutineScope()
    var episodes by remember { mutableStateOf<List<Episode>?>(null) }
    LaunchedEffect(item.id, season) { episodes = runCatching { graph.tmdb.season(item.id, season) }.getOrDefault(emptyList()) }
    val firstFocus = remember { FocusRequester() }
    val sync = graph.providers
    val name = if (season == 0) "Specials" else "Season $season"
    fun meta() = listOf(item.type.path, item.id.toString(), item.title, item.backdropPath ?: "", item.posterPath ?: "").joinToString("|")
    fun done(message: String) {
        Toast.makeText(context, message, if (message.length > 40) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        CardMenu.close()
        refreshAfterChange(graph, MediaType.TV, item.id)
    }
    VfDialog(onDismiss = { CardMenu.close() }) {
        Text(item.title, color = VF.Text, fontSize = l.pageTitle * 0.8f, fontWeight = FontWeight.Bold, maxLines = 2)
        Text(name, color = VF.TextDim, fontSize = l.meta)
        Spacer(Modifier.height(16.dp))
        val eps = episodes
        if (eps == null) Loading() else {
            val airedEps = eps.filter(::aired)
            val watched = airedEps.count { graph.watch.episode(item.id, it.season, it.number).watched }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.widthIn(min = 300.dp)) {
                val allWatched = airedEps.isNotEmpty() && watched == airedEps.size
                if (!allWatched) PillButton("Mark $name as watched", focusRequester = firstFocus, primary = true, onClick = {
                    // Oldest first, so the newest episode counts as the last one watched.
                    graph.prefs.markWatchedLocally(airedEps.map { graph.prefs.progressKey(item.id, it.season, it.number) }, meta())
                    scope.launch {
                        val ok = sync.markWatched(MediaType.TV, item.id, season, null)
                        clearPausedEpisodes(graph, item.id, season)
                        done(sync.outcome(ok, "$name marked as watched"))
                    }
                })
                if (watched > 0) PillButton("Mark $name as unwatched", focusRequester = if (allWatched) firstFocus else null, primary = allWatched, onClick = {
                    graph.prefs.allProgress().filter { it.key.startsWith("e:${item.id}:$season:") }.forEach { graph.prefs.clearProgress(it.key) }
                    scope.launch {
                        val ok = sync.markUnwatched(MediaType.TV, item.id, season, null)
                        done(sync.outcome(ok, "$name marked as unwatched"))
                    }
                })
                if (airedEps.isEmpty()) {
                    Text("Nothing in this season has aired yet.", color = VF.TextDim, fontSize = l.body)
                    PillButton("OK", focusRequester = firstFocus, onClick = { CardMenu.close() })
                }
            }
            RequestFocusOnce(firstFocus)
        }
    }
}

/** Hold OK on a list tile: like or unlike it (lists you made can't be liked), or open it. */
@Composable
private fun ListTileMenu(list: TraktList) {
    val context = LocalContext.current
    val graph = context.graph
    val nav = LocalNav.current
    val l = LocalLayout.current
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    val trakt = graph.trakt
    // Liking is a Trakt thing; lists from other services just open.
    val isTrakt = list.service == "trakt"
    val mine = !isTrakt || trakt.cachedMyLists().any { it.id == list.id && it.user == list.user }
    var liked by remember(list.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(list.id) {
        if (trakt.linked && !mine) liked = runCatching { trakt.likedLists().any { it.id == list.id } }.getOrNull() ?: false
    }
    var busy by remember { mutableStateOf(false) }
    VfDialog(onDismiss = { CardMenu.close() }) {
        Text(list.name, color = VF.Text, fontSize = l.pageTitle * 0.8f, fontWeight = FontWeight.Bold, maxLines = 2)
        if (list.userName.isNotBlank()) Text("by ${list.userName}", color = VF.TextDim, fontSize = l.meta)
        Spacer(Modifier.height(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.widthIn(min = 300.dp)) {
            PillButton("Open list", focusRequester = firstFocus, primary = true, onClick = {
                CardMenu.close()
                nav.push(Screen.Grid(listTitle(list), listPath(list)))
            })
            when {
                mine -> {}
                !trakt.linked -> PillButton("Like list (link Trakt first)", onClick = {
                    CardMenu.close()
                    Toast.makeText(context, "Link Trakt in Settings > Accounts to like lists.", Toast.LENGTH_LONG).show()
                })
                else -> {
                    val on = liked
                    PillButton(
                        when { busy -> "Saving…"; on == null -> "Like…"; on -> "Unlike list"; else -> "Like list" },
                        onClick = {
                            if (on == null || busy) return@PillButton
                            busy = true
                            scope.launch {
                                val r = if (on) trakt.unlike(list) else trakt.like(list)
                                busy = false
                                if (r.ok) {
                                    UiCache.clearPrefix("p:trakt_liked")
                                    Rows.invalidatePersonal()
                                }
                                Toast.makeText(context, if (!r.ok) r.error ?: "That didn't work" else if (on) "Unliked ${list.name}" else "Liked ${list.name}", Toast.LENGTH_SHORT).show()
                                CardMenu.close()
                            }
                        },
                    )
                }
            }
        }
        RequestFocusOnce(firstFocus)
    }
}

/**
 * Adds a title to favorites, or takes it off; true when it's now a favorite. Whether it goes under
 * Favorite Anime is worked out when it's added (from TMDb when the card doesn't say).
 */
suspend fun toggleFavorite(graph: AppGraph, item: MediaItem): Boolean {
    if (graph.favorites.has(item.type, item.id)) {
        graph.favorites.remove(item.type, item.id)
        Rows.invalidateFavorites()
        return false
    }
    val full = if (item.genreIds.isEmpty()) runCatching { graph.tmdb.basic(item.type, item.id) }.getOrNull() ?: item else item
    val anime = runCatching { com.adamsbuilds.valflix.tmdb.AnimeRule.isAnime(graph.tmdb, full) }.getOrDefault(false)
    graph.favorites.add(item.type, item.id, anime)
    Rows.invalidateFavorites()
    return true
}

/** After marking a show or season watched: drops the provider's paused spots on its episodes, so none keeps a progress bar. */
private suspend fun clearPausedEpisodes(graph: com.adamsbuilds.valflix.AppGraph, showId: Int, season: Int?) {
    graph.watch.showProgress(showId).keys.filter { season == null || it.first == season }
        .forEach { (s, e) -> graph.providers.clearPlayback(MediaType.TV, showId, s, e) }
}

/** "TorBox didn't take it: it's flagged as an infringing file", with the debrid's own reason when it gave one. */
fun cloudRefusal(d: com.adamsbuilds.valflix.debrid.DebridService): String =
    d.lastCloudError?.let { "${d.name} didn't take it: $it" } ?: "${d.name} didn't take it. Try again later."
