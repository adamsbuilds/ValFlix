package com.adamsbuilds.valflix.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.adamsbuilds.valflix.accounts.NextUp
import com.adamsbuilds.valflix.accounts.WatchMark
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.player.Trailers
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay

@Composable
fun DetailsScreen(type: MediaType, id: Int) {
    val graph = LocalContext.current.graph
    var details by remember { mutableStateOf<Details?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(type, id) {
        details = graph.tmdb.details(type, id)
        failed = details == null
    }
    val d = details
    when {
        d != null -> DetailsContent(d)
        failed -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Couldn't load this title.", color = VF.TextDim) }
        else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Loading() }
    }
}

@OptIn(ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun DetailsContent(d: Details, initialEpisodes: List<Episode> = emptyList(), initialCollection: com.adamsbuilds.valflix.tmdb.MovieCollection? = null) {
    val context = LocalContext.current
    val graph = context.graph
    val nav = LocalNav.current
    val l = LocalLayout.current
    val scope = rememberCoroutineScope()
    val screenH = LocalConfiguration.current.screenHeightDp.dp
    val prefsVersion by graph.prefs.version.collectAsState()
    val item = d.item
    // The movie's collection (box set), when it's in one: one more TMDb request, kept for hours.
    var collection by remember(item.id) { mutableStateOf(initialCollection) }
    LaunchedEffect(d.info.collectionId) {
        if (item.type == MediaType.MOVIE && d.info.collectionId > 0)
            collection = runCatching { graph.tmdb.collection(d.info.collectionId) }.getOrNull()?.takeIf { it.parts.size > 1 }
    }
    // Back from the collection (its page, or a film opened from its row): focus returns there, not to Play.
    var backToCollection by rememberSaveable(item.id) { mutableStateOf<String?>(null) }
    val collectionButton = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    var playFocusedOnce by remember { mutableStateOf(false) }
    var trailerLoading by remember { mutableStateOf(false) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var inWatchlist by remember(d.item.id) { mutableStateOf<Boolean?>(null) }
    var watchlistBusy by remember { mutableStateOf(false) }
    var buttonsFocused by remember { mutableStateOf(false) }
    // The Watchlist button is the watch provider's (other services' watchlists are under Add to list…).
    val provider = graph.providers.current
    LaunchedEffect(d.item.id, provider.id) {
        inWatchlist = null
        if (provider.hasWatchlist) inWatchlist = runCatching { provider.inWatchlist(d.item.type, d.item.id) }.getOrNull()
    }
    // IMDb, Rotten Tomatoes, Metacritic… from MDBList, when it's linked (Appearance › Ratings from MDBList),
    // each source switchable in Settings. TMDb's own score joins them as an icon (and leaves the info line's ★).
    val ratingsOn = graph.mdblist.linked && graph.prefs.bool("ratings.mdblist", true)
    fun sourceOn(source: String) = graph.prefs.bool(com.adamsbuilds.valflix.accounts.RatingSources.key(ratingSwitch(source)), true)
    val tmdbIcon = ratingsOn && sourceOn("tmdb") && item.rating > 0
    var mdbRatings by remember(d.item.id) { mutableStateOf<List<com.adamsbuilds.valflix.accounts.Rating>>(emptyList()) }
    LaunchedEffect(d.item.id) {
        if (ratingsOn) mdbRatings = runCatching { graph.mdblist.ratings(d.item.type, d.item.id) }.getOrDefault(emptyList())
        InfoRatings.put(d.item.type, d.item.id, mdbRatings)
    }
    val ratings = remember(mdbRatings, tmdbIcon, prefsVersion) {
        val all = mdbRatings.filter { it.source != "tmdb" } +
            (if (tmdbIcon) listOf(com.adamsbuilds.valflix.accounts.Rating("tmdb", "TMDb", "%.1f".format(java.util.Locale.US, item.rating), item.rating)) else emptyList())
        all.filter { sourceOn(it.source) }
            .sortedBy { com.adamsbuilds.valflix.accounts.MdbListAccount.RATING_ORDER.indexOf(it.source).let { i -> if (i < 0) 99 else i } }
    }
    // TV and tablet: the episode focused in the episode row puts its own title, plot and ratings at the top
    // of the page (in the show's place, until focus leaves the episodes); its card keeps just its picture and
    // "EPISODE 2 · 50m · DEC 7, 2026". Phones keep the title and plot on the cards: the top has scrolled away.
    val epAtTop = !l.isPhone && item.type == MediaType.TV
    var focusedEp by remember(d.item.id) { mutableStateOf<Episode?>(null) }
    var traktEpRatings by remember(d.item.id) { mutableStateOf<Map<Pair<Int, Int>, Double>?>(null) }
    val anyEpFocused = focusedEp != null
    LaunchedEffect(d.item.id, anyEpFocused) {
        if (anyEpFocused && traktEpRatings == null && ratingsOn && sourceOn("trakt"))
            traktEpRatings = runCatching { graph.trakt.episodeRatings(d.item.id) }.getOrNull() ?: emptyMap()
    }
    // An episode's own ratings: Trakt's and TMDb's (the services that rate single episodes). None: the row is left empty.
    val epRatings: List<com.adamsbuilds.valflix.accounts.Rating>? = focusedEp?.let { ep ->
        buildList {
            traktEpRatings?.get(ep.season to ep.number)?.let { v ->
                add(com.adamsbuilds.valflix.accounts.Rating("trakt", "Trakt", "${kotlin.math.round(v * 10).toInt()}%", v * 10))
            }
            if (ratingsOn && ep.votes > 0 && ep.rating > 0)
                add(com.adamsbuilds.valflix.accounts.Rating("tmdb", "TMDb", "%.1f".format(java.util.Locale.US, ep.rating), ep.rating))
        }.filter { sourceOn(it.source) }
            .sortedBy { com.adamsbuilds.valflix.accounts.MdbListAccount.RATING_ORDER.indexOf(it.source).let { i -> if (i < 0) 99 else i } }
    }
    var ratingsHeight by remember(d.item.id) { mutableIntStateOf(0) }
    // Back on the buttons = back at the very top, logo included. Waits for the focus scroll to settle first.
    LaunchedEffect(buttonsFocused) {
        if (buttonsFocused) {
            kotlinx.coroutines.delay(60)
            if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) listState.smoothScrollToItem(0)
        }
    }

    val realSeasons = d.seasons.filter { it.number > 0 }.ifEmpty { d.seasons }
    var seasonNo by rememberSaveable { mutableIntStateOf(realSeasons.firstOrNull()?.number ?: 1) }
    // Opening a show starts on the season (and episode) you're up to, once; after that it's yours to change.
    var seasonPicked by rememberSaveable { mutableStateOf(false) }
    var showLoaded by remember { mutableStateOf(item.type != MediaType.TV) }
    var scrollToEpisode by remember { mutableStateOf<Int?>(null) }
    /** The season whose episodes the row last showed (to tell a season switch from the page opening). */
    var seasonShown by remember { mutableStateOf<Int?>(null) }
    val seasonRowState = androidx.compose.foundation.lazy.rememberLazyListState()
    val episodeRowState = androidx.compose.foundation.lazy.rememberLazyListState()
    // How the episode row places a card when you move onto it (the same rule its own scrolling follows).
    val episodeRowSpec = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
    // The episode row's sizes (it spans the screen), for opening it in place without waiting for it to be drawn.
    val epDensity = androidx.compose.ui.platform.LocalDensity.current
    val epRowWidthPx = with(epDensity) { LocalConfiguration.current.screenWidthDp.dp.toPx() }
    val epCardPx = with(epDensity) { l.episodeWidth.toPx() }
    val epGapPx = with(epDensity) { l.gap.toPx() }
    val epEdgePx = with(epDensity) { l.edge.toPx() }
    // The episode you were last on in each season: coming back into the row (from the seasons above
    // or the cast below) lands on it, so the row doesn't jump to whichever card is nearest.
    val lastEpisode = remember { androidx.compose.runtime.mutableStateMapOf<Int, Int>() }
    val episodeFocus = remember { HashMap<String, FocusRequester>() }
    val episodesOnScreen = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    val seasonFocus = remember { HashMap<Int, FocusRequester>() }
    val seasonsOnScreen = remember { androidx.compose.runtime.mutableStateMapOf<Int, Boolean>() }
    /** The season showing, if its button is on screen to take focus. */
    fun selectedSeasonFocus(): FocusRequester =
        seasonFocus[seasonNo]?.takeIf { seasonsOnScreen[seasonNo] == true } ?: FocusRequester.Default
    var episodes by remember { mutableStateOf(initialEpisodes) }
    LaunchedEffect(item.id) {
        // The cloud marks (on the page and its episodes), read again if more than 5 minutes old.
        graph.sources.cloud.refreshMarks(graph.tmdb)
        graph.watch.refresh()
        if (item.type == MediaType.TV) runCatching { graph.watch.loadShow(item.id, d.imdbId) }
        showLoaded = true
    }
    // An episode may be streaming before its official date: checked when the page opens, then the page reads again.
    var earlyFound by remember(item.id) { mutableStateOf(0) }
    LaunchedEffect(item.id) {
        if (item.type == MediaType.TV && graph.early.ensure(item.id)) {
            earlyFound++
            runCatching { graph.watch.loadShow(item.id, d.imdbId, force = true) }
        }
    }
    // Which of this season's episodes your own servers have, for their marks.
    LaunchedEffect(item.id, seasonNo) { if (item.type == MediaType.TV) runCatching { graph.servers.loadSeason(item.id, seasonNo) } }
    // Episodes that are out and have no picture yet: TVmaze may have them.
    var picturesFound by remember(item.id) { mutableStateOf(0) }
    LaunchedEffect(item.id, seasonNo) {
        if (item.type == MediaType.TV && runCatching { graph.pictures.look(item.id, seasonNo) }.getOrDefault(false)) picturesFound++
    }
    LaunchedEffect(seasonNo, earlyFound, picturesFound) {
        if (item.type == MediaType.TV) graph.tmdb.season(item.id, seasonNo).takeIf { it.isNotEmpty() }?.let { episodes = it }
    }
    // Exact air times for this season's upcoming episodes (only asked for when there are some).
    var airTimes by remember(item.id) { mutableStateOf<Map<Pair<Int, Int>, Long>>(emptyMap()) }
    LaunchedEffect(item.id, episodes) {
        if (item.type != MediaType.TV) return@LaunchedEffect
        val wanted = episodes.filter { mightBeUpcoming(it, d.lastAired) }.map { it.season to it.number }
        if (wanted.isEmpty() || wanted.all { it in airTimes }) return@LaunchedEffect
        airTimes = airTimes + graph.airTimes.forShow(item.id, wanted)
    }

    // What the Play button should do: the shared next-episode check (resume, next aired, or rewatch).
    val traktEpisodes = graph.watch.watchedEpisodes(item.id)
    var plan by remember { mutableStateOf<NextUp.Plan?>(null) }
    // True once the plan was worked out with the account's watched episodes in (so the page opens on the right season).
    var planComplete by remember { mutableStateOf(false) }
    LaunchedEffect(prefsVersion, d, traktEpisodes, showLoaded, earlyFound) {
        // Worked out straight away from what's known, and again once the account's watched episodes are in.
        if (item.type != MediaType.TV) return@LaunchedEffect
        val loaded = showLoaded
        plan = runCatching {
            NextUp.plan(d, NextUp.position(graph, item.id), { n -> graph.tmdb.season(item.id, n) })
        }.getOrNull()
        if (loaded) planComplete = true
    }

    LaunchedEffect(planComplete, plan) {
        val p = plan ?: return@LaunchedEffect
        if (!planComplete || seasonPicked) return@LaunchedEffect
        seasonPicked = true
        // Opens on the episode you're up to (or, when caught up, the last one you watched).
        val (s, e) = p.landOn ?: return@LaunchedEffect
        if (realSeasons.none { it.number == s }) return@LaunchedEffect
        seasonShown = s
        seasonNo = s
        scrollToEpisode = e
        lastEpisode[s] = e
        val seasonIndex = realSeasons.distinctBy { it.number }.indexOfFirst { it.number == s }
        if (seasonIndex > 0) runCatching { seasonRowState.scrollToItem(seasonIndex) }
    }
    // Switching seasons: the row starts on episode 1 when the season is all watched or not started, or on
    // the episode you're up to when it's part way, not wherever the last season's row happened to be.
    LaunchedEffect(episodes, seasonNo) {
        if (item.type != MediaType.TV) return@LaunchedEffect
        val all = episodes.distinctBy { it.number }
        // Still the last season's episodes (the new ones are on their way).
        if (all.isEmpty() || all.any { it.season != seasonNo }) return@LaunchedEffect
        val before = seasonShown
        seasonShown = seasonNo
        if (before == null || before == seasonNo || scrollToEpisode != null) return@LaunchedEffect
        val aired = all.filter { upcomingFor(it, airTimes, d.lastAired) == null }.ifEmpty { all }
        val watched = aired.map { graph.watch.episode(item.id, it.season, it.number).watched }
        val target = if (watched.all { it } || watched.none { it }) all.first().number
            else {
                val lastWatched = watched.lastIndexOf(true)
                (aired.drop(lastWatched + 1).firstOrNull() ?: aired[watched.indexOf(false)]).number
            }
        lastEpisode[seasonNo] = target
        scrollToEpisode = target
    }
    LaunchedEffect(episodes, scrollToEpisode) {
        val e = scrollToEpisode ?: return@LaunchedEffect
        val index = episodes.distinctBy { it.number }.indexOfFirst { it.season == seasonNo && it.number == e }
        if (index >= 0) {
            scrollToEpisode = null
            runCatching {
                // On a TV the row opens with the card straight where moving down onto it will put it (the
                // episodes before it showing), worked out before the row is drawn, so nothing shifts when you
                // go down to the episodes. The row's own focus rule says where that is; the start of the list
                // stops it like it stops the focus (it can't scroll back past the first episode), and so does
                // the end (the row never leaves empty space after the last one).
                val target = if (!l.isTv || epRowWidthPx <= 0f) null
                    else -episodeRowSpec.calculateScrollDistance(0f, epCardPx, epRowWidthPx)
                if (target == null || target <= epEdgePx) episodeRowState.scrollToItem(index)
                else {
                    val step = epCardPx + epGapPx
                    // How far along the row's content its left edge starts, so the card lands at [target].
                    val from = (index * step - (target - epEdgePx)).coerceAtLeast(0f)
                    val first = (from / step).toInt()
                    episodeRowState.scrollToItem(first, (from - first * step).toInt())
                }
            }
        }
    }

    // Where playback would pick up: ValFlix's own resume point while it's the watch provider, else the provider's (as a percent).
    fun resumePoint(ep: Episode?): ResumePoint? {
        if (graph.providers.showsLocalProgress) graph.prefs.getProgress(graph.prefs.progressKey(item.id, ep?.season, ep?.number))?.let { (pos, dur) ->
            if (pos > 60_000 && (dur <= 0 || pos.toDouble() / dur < 0.92)) return ResumePoint(pos, null)
        }
        val mark = if (ep == null) graph.watch.movie(item.id) else graph.watch.episode(item.id, ep.season, ep.number)
        val p = mark.progress
        return if (p != null && p in 0.02f..0.92f) ResumePoint(null, p * 100f) else null
    }
    var askResume by remember { mutableStateOf<Pair<Episode?, ResumePoint>?>(null) }
    fun start(ep: Episode?) {
        val r = resumePoint(ep)
        if (r == null) nav.push(Screen.Sources(d, ep)) else askResume = ep to r
    }

    fun playShow() {
        scope.launch {
            val p = plan ?: runCatching { NextUp.plan(graph, d) }.getOrNull()?.also { plan = it }
            val ep = p?.episode
            if (ep != null) start(ep) else Toast.makeText(context, "Couldn't find an episode to play.", Toast.LENGTH_SHORT).show()
        }
    }

    Box(Modifier.fillMaxSize()) {
        BackdropLayer(Tmdb.img(item.backdropPath, if (l.isPhone) "w780" else "w1280"))
        // Android TV's default scrolling pulls whatever is focused to ~30% down the screen, which pushed this
        // page up (cutting off the logo) the moment Play took focus. Here the page only scrolls as far as needed.
        // Rows across the page keep the TV's usual sideways scrolling (as on Home).
        val rowSpec = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
        @Composable
        fun SidewaysRow(content: @Composable () -> Unit) =
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowSpec, content = content)
        // On a TV the page is moved by one thing only: each section takes the page to its own place
        // (the top for the buttons, seasons and episodes; scrolled up for the cast and More Like This).
        // Android's own follow-the-focus scrolling is off, so presses never land mid-scroll.
        val tv = l.isTv
        val margin = with(androidx.compose.ui.platform.LocalDensity.current) { 24.dp.toPx() }
        var pageJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        // Where the page and each section are, measured directly: a section just below the screen
        // (the cast, under the episodes) isn't in the list's "visible" items, so it's found this way.
        val pageCoords = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(1) }
        val sectionCoords = remember { HashMap<String, androidx.compose.ui.layout.LayoutCoordinates>() }
        fun Modifier.section(key: String) = this.then(Modifier.onGloballyPositioned { sectionCoords[key] = it })
        /** Scrolls just enough that sections [first]..[last] are wholly on screen, [edge] from the edges (the top of [first] wins). */
        suspend fun reveal(first: String, last: String, edge: Float) {
            val page = pageCoords[0]?.takeIf { it.isAttached } ?: return
            val a = sectionCoords[first]?.takeIf { it.isAttached } ?: sectionCoords[last]?.takeIf { it.isAttached } ?: return
            val b = sectionCoords[last]?.takeIf { it.isAttached } ?: a
            val top = page.localPositionOf(a, androidx.compose.ui.geometry.Offset.Zero).y
            val bottom = page.localPositionOf(b, androidx.compose.ui.geometry.Offset(0f, b.size.height.toFloat())).y
            val viewStart = edge
            val viewEnd = page.size.height - edge
            val distance = when {
                bottom > viewEnd -> minOf(bottom - viewEnd, top - viewStart).coerceAtLeast(0f)
                top < viewStart -> top - viewStart
                else -> 0f
            }
            if (kotlin.math.abs(distance) >= 1f) listState.glideBy(distance)
        }
        /**
         * Puts section [key] (item [index] of the page) at the top of the screen. Going up, focus reaches a section
         * that's still wholly above the screen: the list doesn't count it as visible, so it's found by where it is.
         * Without that the page stayed put and the focused card sat out of sight.
         */
        suspend fun toSection(key: String, index: Int) {
            val page = pageCoords[0]?.takeIf { it.isAttached }
            val at = sectionCoords[key]?.takeIf { it.isAttached }
            if (page != null && at != null) listState.glideBy(page.localPositionOf(at, androidx.compose.ui.geometry.Offset.Zero).y)
            // Nothing left to do when that got there.
            listState.smoothScrollToItem(index)
        }
        fun pageTo(block: suspend () -> Unit) {
            pageJob?.cancel()
            pageJob = scope.launch { runCatching { block() } }
        }
        // How tall the top of the page (logo, details, buttons) was when last on screen: once it has
        // scrolled away and been unloaded, this is how far above the seasons the top of the page is.
        val headerHeight = remember { FloatArray(1) }
        /**
         * Back to the first screen (exactly as the page opens): one glide, worked out from wherever the
         * page is now. Already there (moving between Play, seasons and episodes): nothing moves.
         */
        fun pageTop() = pageTo {
            val page = pageCoords[0]?.takeIf { it.isAttached }
            fun topOf(key: String) = sectionCoords[key]?.takeIf { it.isAttached && page != null }
                ?.let { page!!.localPositionOf(it, androidx.compose.ui.geometry.Offset.Zero).y }
            val distance = topOf("top")
                ?: topOf("seasons")?.let { st -> if (headerHeight[0] > 0f) st - headerHeight[0] else null }
            when {
                distance == null -> listState.animateScrollToItem(0)
                kotlin.math.abs(distance) >= 1f -> listState.glideBy(distance)
            }
        }
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides if (tv) pageScrollsItself else scrollOnlyAsNeeded) {
        LazyColumn(Modifier.fillMaxSize().onGloballyPositioned { pageCoords[0] = it }, state = listState, contentPadding = PaddingValues(bottom = 60.dp)) {
            item(key = "top") {
                // Grows to fit its content (never squashes the buttons) and sits at the bottom of the first screen.
                Column(
                    Modifier
                        .onFocusChanged { f -> if (tv && f.hasFocus) pageTop() }
                        .section("top")
                        .onGloballyPositioned { headerHeight[0] = it.size.height.toFloat() }
                        .fillMaxWidth()
                        .heightIn(min = l.screenH * 0.45f)
                        .padding(horizontal = l.edge)
                        // Starts just inside the TV-safe margin: room for shows' episodes (3-line plots) and movies' cast.
                        .padding(top = l.safeV + l.topInset + 8.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.Bottom,
                ) {
                    // On TVs the text takes a fixed 55% of the screen, the same on every page.
                    Column(if (l.isTv) Modifier.width(l.screenW * 0.55f) else Modifier.fillMaxWidth(if (l.isPhone) 1f else 0.5f)) {
                        val logo = Tmdb.img(d.logoPath, "w500")
                        if (logo != null) {
                            AsyncImage(
                                model = logo, contentDescription = item.title, contentScale = ContentScale.Fit,
                                alignment = Alignment.BottomStart,
                                modifier = Modifier.heightIn(max = if (l.isPhone) 56.dp else 64.dp).widthIn(max = 320.dp).fillMaxWidth(),
                            )
                        } else Text(item.title, color = VF.Text, fontSize = l.heroTitle, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(6.dp))
                        Text(metaLine(item, d, genres = 2, star = !tmdbIcon,
                            // With an episode focused, the ★ is that episode's TMDb score (none yet: no ★).
                            starRating = focusedEp?.let { if (it.votes > 0) it.rating else 0.0 } ?: item.rating), color = VF.TextDim, fontSize = l.meta, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (ratings.isNotEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            // An episode's ratings in the show's place; the row keeps the show's height so nothing below moves.
                            val minH = with(androidx.compose.ui.platform.LocalDensity.current) { ratingsHeight.toDp() }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.heightIn(min = if (epRatings != null) minH else 0.dp)
                                    .onSizeChanged { if (epRatings == null) ratingsHeight = it.height },
                            ) {
                                (epRatings ?: ratings).forEach { RatingChip(it) }
                            }
                        }
                        val ep = focusedEp
                        // The line above the plot: the show's tagline, or the focused episode's "S1 E2 · title".
                        // A show page on TV keeps that line (blank if there's no tagline) and three lines of plot
                        // whatever is shown, so moving onto and off the episodes never moves the page.
                        val heading = if (ep != null) episodeHeadline(ep) else d.tagline
                        if (heading.isNotBlank() || epAtTop) {
                            Spacer(Modifier.height(6.dp))
                            Text(heading.ifBlank { " " }, color = VF.Text, fontSize = l.body, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.height(6.dp))
                        // Movies have the room for 5 lines (no episodes below); shorter plots just take less.
                        // Justified, so the lines reach the same right edge as the line above.
                        AutoScrollText(
                            if (ep != null) ep.overview.ifBlank { "No description for this episode yet." } else item.overview,
                            color = VF.TextDim, fontSize = l.body, lineHeight = l.body * 1.35f,
                            maxLines = if (item.type == MediaType.MOVIE) 5 else 3, fixedHeight = epAtTop,
                            textAlign = TextAlign.Justify,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        // Coming up from below always lands on Play/Resume, not Trailer or Watchlist.
                        modifier = Modifier
                            .onFocusChanged { f -> buttonsFocused = f.hasFocus }
                            .focusProperties { enter = { dir -> if (dir == androidx.compose.ui.focus.FocusDirection.Up) playFocus else FocusRequester.Default } }
                            .focusGroup(),
                    ) {
                        // On a show page, Down from any of these buttons (Play, Trailer, Watchlist, Favorite)
                        // goes to the season row, landing on the season that's open, never past it to the episodes.
                        val downToSeason = if (item.type == MediaType.TV) Modifier.focusProperties { down = selectedSeasonFocus() } else Modifier
                        val movieResumePoint = if (item.type == MediaType.MOVIE) remember(prefsVersion, graph.watch.movie(item.id)) { resumePoint(null) } else null
                        val label = when {
                            movieResumePoint != null -> "Resume " + movieResumePoint.label()
                            item.type == MediaType.MOVIE -> "Play"
                            else -> plan?.label ?: "Play"
                        }
                        PillButton(label, Icons.Filled.PlayArrow, onClick = {
                            if (item.type == MediaType.MOVIE) start(null) else playShow()
                        }, modifier = downToSeason, focusRequester = playFocus, primary = true)
                        if (d.trailerKeys.isNotEmpty()) {
                            PillButton(if (trailerLoading) "Loading…" else "Trailer", onClick = {
                                if (!trailerLoading) scope.launch {
                                    trailerLoading = true
                                    val ok = Trailers.play(context, d.trailerKeys, item.title, item.year)
                                    trailerLoading = false
                                    if (!ok) Toast.makeText(context, "Couldn't play the trailer: " + (Trailers.lastError ?: "unknown error"), Toast.LENGTH_LONG).show()
                                }
                            }, modifier = downToSeason)
                        }
                        // Dropped (from Continue Watching / Next Episode, here or on the service): Un-drop brings it back.
                        var dropped by remember(item.type, item.id, provider.id) { mutableStateOf(false) }
                        LaunchedEffect(item.type, item.id, provider.id) {
                            dropped = graph.providers.drops.isDropped(provider, item.type, item.id)
                        }
                        if (dropped) PillButton("Un-drop", onClick = {
                            scope.launch {
                                graph.providers.drops.undrop(provider, item.type, item.id, "Un-drop on the title page")
                                dropped = false
                                UiCache.clear()
                                Toast.makeText(context, "${item.title} is back in your rows", Toast.LENGTH_SHORT).show()
                            }
                        }, modifier = downToSeason)
                        if (provider.hasWatchlist) {
                            val onList = inWatchlist == true
                            PillButton(
                                if (watchlistBusy) "Saving…" else if (onList) "Remove from Watchlist" else "Add to Watchlist",
                                if (onList) Icons.Filled.Close else Icons.Filled.Add,
                                onClick = {
                                    if (!watchlistBusy) scope.launch {
                                        watchlistBusy = true
                                        val ok = if (onList) provider.removeFromWatchlist(item.type, item.id)
                                        else provider.addToWatchlist(item.type, item.id)
                                        watchlistBusy = false
                                        if (ok) { inWatchlist = !onList; UiCache.clear(); ListMembership.forgetWatchlist(provider.id) }
                                        val msg = when {
                                            !ok -> "${provider.name} didn't accept that. Try again."
                                            onList -> "Removed from your ${provider.name} watchlist"
                                            else -> "Added to your ${provider.name} watchlist"
                                        }
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = downToSeason,
                            )
                        }
                        // Favorites (this device, Library): a heart, filled once it's a favorite.
                        val fav = graph.favorites.has(item.type, item.id)
                        PillButton(
                            if (fav) "Favorited" else "Favorite",
                            if (fav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                            onClick = {
                                scope.launch {
                                    val now = toggleFavorite(graph, item)
                                    Toast.makeText(context, if (now) "Added to your favorites" else "Removed from your favorites", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = downToSeason,
                        )
                        // Everything else about the title: release by country, people, production, ratings…
                        PillButton("Info", Icons.Outlined.Info, onClick = { nav.pushFresh(Screen.Info(item.type, item.id)) }, modifier = downToSeason)
                    }
                    // Nothing new to watch: when the next episode airs, or that you're caught up / it's finished.
                    plan?.note?.takeIf { item.type == MediaType.TV }?.let { note ->
                        Spacer(Modifier.height(8.dp))
                        Text(note, color = VF.TextDim, fontSize = l.meta, maxLines = 1)
                    }
                    // Once per visit: this part of the page leaves and comes back as you scroll, and
                    // coming back must not pull focus up to Play (that's what skipped the episodes).
                    if (!playFocusedOnce && backToCollection == null) LaunchedEffect(Unit) {
                        delay(80)
                        runCatching { playFocus.requestFocus() }
                        playFocusedOnce = true
                    }
                }
            }

            if (item.type == MediaType.TV && realSeasons.isNotEmpty()) {
                item(key = "seasons") { SidewaysRow { Column(Modifier.section("seasons").onFocusChanged { f -> if (tv && f.hasFocus) pageTop() }) {
                    // Coming into the season row from above or below lands on the season showing,
                    // so only Left/Right changes it. Hold OK on a season to mark all of it.
                    LazyRow(
                        state = seasonRowState,
                        contentPadding = PaddingValues(horizontal = l.edge, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .focusProperties {
                                enter = {
                                    val fr = seasonFocus[seasonNo]
                                    if (fr != null && seasonsOnScreen[seasonNo] == true) fr else FocusRequester.Default
                                }
                            }
                            .focusGroup(),
                    ) {
                        items(realSeasons.distinctBy { it.number }, key = { it.number }) { s ->
                            val fr = seasonFocus.getOrPut(s.number) { FocusRequester() }
                            androidx.compose.runtime.DisposableEffect(s.number) {
                                seasonsOnScreen[s.number] = true
                                onDispose { seasonsOnScreen.remove(s.number) }
                            }
                            Focusable(
                                onClick = { seasonNo = s.number; seasonPicked = true },
                                onFocus = { seasonNo = s.number; seasonPicked = true },
                                onLongClick = { CardMenu.openSeason(item, s.number) },
                                focusRequester = fr,
                                shape = RoundedCornerShape(50), scale = 1.05f, ring = false,
                            ) { focused ->
                                val selected = s.number == seasonNo
                                // Buttons are numbered ("Season 2"): TMDb's own names can be titles
                                // ("The Silkworm") or "Series 2", which said nothing about the order.
                                Text(
                                    seasonLabel(s.number),
                                    color = if (focused) Color.Black else if (selected) Color.White else VF.TextDim,
                                    fontWeight = FontWeight.SemiBold, fontSize = l.meta, maxLines = 1,
                                    modifier = Modifier
                                        .background(if (focused) Color.White else if (selected) VF.GlassStrong else VF.Glass)
                                        .padding(horizontal = 14.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                    // The season's own title, when it has one, just above its episodes.
                    realSeasons.firstOrNull { it.number == seasonNo }?.let { cur -> seasonTitle(cur) }?.let { title ->
                        Text(
                            title, color = VF.TextDim, fontSize = l.meta, fontWeight = FontWeight.SemiBold, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = l.edge, end = l.edge, bottom = 2.dp),
                        )
                    }
                } } }
                item(key = "episodes") { SidewaysRow { Box(Modifier.section("episodes").onFocusChanged { f ->
                    if (tv && f.hasFocus) pageTop()
                    // Off the episodes: the top goes back to the show.
                    if (!f.hasFocus) focusedEp = null
                }) {
                    LazyRow(
                        state = episodeRowState,
                        contentPadding = PaddingValues(horizontal = l.edge, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(l.gap),
                        // Up from any episode, however far along the row, goes to the season showing
                        // (left alone, Android jumps to whatever is straight above, which skipped the seasons).
                        modifier = Modifier
                            .onPreviewKeyEvent { e ->
                                if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown || e.key != androidx.compose.ui.input.key.Key.DirectionUp) false
                                else {
                                    val fr = selectedSeasonFocus()
                                    fr != FocusRequester.Default && runCatching { fr.requestFocus() }.isSuccess
                                }
                            }
                            // Coming in from above or below: the episode you were last on (or the up-to one),
                            // else the first one showing, never just the nearest card.
                            .focusProperties {
                                enter = {
                                    fun on(k: String) = episodeFocus[k]?.takeIf { episodesOnScreen[k] == true }
                                    val last = lastEpisode[seasonNo]?.let { on("${seasonNo}x$it") }
                                    val firstShowing = episodeRowState.layoutInfo.visibleItemsInfo
                                        .firstOrNull { it.offset >= -it.size / 3 }
                                        ?.let { (it.key as? String)?.let(::on) }
                                    last ?: firstShowing ?: FocusRequester.Default
                                }
                            }
                            .focusGroup(),
                    ) {
                        // Hide unaired episodes (Settings): episodes still to come are left out of the list.
                        val listed = episodes.distinctBy { it.number }.let { all ->
                            if (graph.prefs.hideUnairedEpisodes) all.filter { upcomingFor(it, airTimes, d.lastAired) == null } else all
                        }
                        items(listed, key = { "${it.season}x${it.number}" }) { ep ->
                            val k = "${ep.season}x${ep.number}"
                            val fr = episodeFocus.getOrPut(k) { FocusRequester() }
                            androidx.compose.runtime.DisposableEffect(k) {
                                episodesOnScreen[k] = true
                                onDispose { episodesOnScreen.remove(k) }
                            }
                            EpisodeCard(
                                ep, graph.watch.episode(item.id, ep.season, ep.number), backdrop = item.backdropPath ?: d.item.backdropPath,
                                upcoming = upcomingFor(ep, airTimes, d.lastAired),
                                inCloud = graph.prefs.cloudScrape && graph.sources.cloud.version >= 0 && graph.sources.cloud.hasEpisode(item.id, ep.season, ep.number),
                                onServers = if (graph.servers.version >= 0) graph.servers.episodeOn(item.id, ep.season, ep.number) else emptyList(),
                                onLongClick = { CardMenu.open(item, ep) },
                                focusRequester = fr,
                                onFocus = { lastEpisode[ep.season] = ep.number; if (epAtTop) focusedEp = ep },
                                compact = epAtTop,
                            ) { start(ep) }
                        }
                    }
                } } }
            }

            if (d.cast.isNotEmpty()) {
                item(key = "cast") { Column(Modifier.section("cast").onFocusChanged { f ->
                    // Below the episodes the page has to move up to show the cast (names too) in full.
                    // A second look puts it right if the page was still moving at the first (quick presses).
                    if (f.hasFocus) pageTo { if (!tv) delay(60); repeat(2) { reveal("cast", "cast", margin) } }
                }) {
                    Text("Cast & Crew", color = VF.Text, fontSize = l.rowTitle, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = l.edge, top = 12.dp))
                    // Moving onto the cast (from above or below) always lands on the first person, never the nearest one.
                    val castState = androidx.compose.foundation.lazy.rememberLazyListState()
                    val firstCast = remember { FocusRequester() }
                    SidewaysRow { LazyRow(
                        state = castState,
                        contentPadding = PaddingValues(horizontal = l.edge, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(l.gap),
                        modifier = Modifier.focusProperties {
                            enter = {
                                if (castState.firstVisibleItemIndex == 0) firstCast
                                else {
                                    // Scrolled along: back to the start first, then onto the first person.
                                    scope.launch { castState.scrollToItem(0); runCatching { firstCast.requestFocus() } }
                                    FocusRequester.Cancel
                                }
                            }
                        }.focusGroup(),
                    ) {
                        itemsIndexed(d.cast) { i, c ->
                            Column(Modifier.width(l.castSize + 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                // Coming back from their page, this page starts fresh (top, Play focused).
                                Focusable(onClick = { if (c.id > 0) nav.pushFresh(Screen.Person(c.id, c.name)) }, shape = CircleShape, modifier = Modifier.size(l.castSize),
                                    focusRequester = if (i == 0) firstCast else null) { _ ->
                                    Box(Modifier.fillMaxSize().background(Color(0xFF26262E)), contentAlignment = Alignment.Center) {
                                        val url = Tmdb.img(c.profilePath, "w185")
                                        if (url != null) AsyncImage(url, c.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                        else Text(c.name.split(" ").mapNotNull { it.firstOrNull()?.toString() }.take(2).joinToString(""), color = VF.TextDim, fontSize = l.rowTitle)
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(c.name, color = VF.Text, fontSize = l.small, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                                Text(c.character, color = VF.TextFaint, fontSize = l.small, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                            }
                        }
                    } }
                } }
            }

            // The collection this movie belongs to (a box set): its films in order, and the collection's own page.
            collection?.let { c ->
                item(key = "collection") {
                    Column(Modifier.section("collection").onFocusChanged { f ->
                        if (f.hasFocus) pageTo {
                            if (!tv) delay(60)
                            // Details is last, with More Like This (when there is one) between.
                            toSection("collection", (listState.layoutInfo.totalItemsCount - if (d.recommendations.isNotEmpty()) 3 else 2).coerceAtLeast(0))
                        }
                    }) {
                        Spacer(Modifier.height(6.dp))
                        val (seen, _) = collectionProgress(graph, c)
                        val out = c.released().size
                        // The button first and the count after it: both always in the same place.
                        Row(Modifier.padding(horizontal = l.edge), verticalAlignment = Alignment.CenterVertically) {
                            PillButton("Open ${c.name}", focusRequester = collectionButton, onClick = {
                                backToCollection = "button"
                                // Came here from that collection: back to it (your place kept) rather than a second copy.
                                if (!nav.backIfUnder(Screen.Collection(c.id))) nav.push(Screen.Collection(c.id))
                            })
                            Spacer(Modifier.width(14.dp))
                            Text(
                                if (out > 0) "$seen of $out watched" else "${c.parts.size} films",
                                color = VF.TextDim, fontSize = l.meta,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        val cardBack = backToCollection?.takeIf { it != "button" }
                        SidewaysRow {
                            ShelfRow(
                                c.name, c.parts,
                                onClick = { if (it.id != item.id) { backToCollection = it.key(); nav.open(it) } },
                                restoreKey = cardBack,
                                onRestored = { backToCollection = null; playFocusedOnce = true },
                            )
                        }
                        if (backToCollection == "button") LaunchedEffect(Unit) {
                            delay(120)
                            if (runCatching { collectionButton.requestFocus() }.isSuccess) { backToCollection = null; playFocusedOnce = true }
                        }
                    }
                }
            }
            if (d.recommendations.isNotEmpty()) {
                item(key = "more") {
                    // The last row before Details: scrolled to the top so whole cards (posters too) and their names show.
                    Column(Modifier.section("more").onFocusChanged { f ->
                        if (f.hasFocus) pageTo {
                            if (!tv) delay(60)
                            toSection("more", (listState.layoutInfo.totalItemsCount - 2).coerceAtLeast(0))
                        }
                    }) {
                        Spacer(Modifier.height(6.dp))
                        // Coming back from one of these, this page starts fresh (top, Play focused).
                        SidewaysRow { ShelfRow("More Like This", d.recommendations, onClick = { if (it.id < 0) nav.open(it) else nav.pushFresh(Screen.Detail(it.type, it.id)) }) }
                    }
                }
            }
            // The facts people ask about most (country, language, release, rating…), and More info for the rest.
            item(key = "details") {
                Column {
                    Spacer(Modifier.height(18.dp))
                    DetailsBlock(d, onMore = { nav.pushFresh(Screen.Info(item.type, item.id)) }, onFocus = {
                        pageTo { listState.smoothScrollToItem((listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)) }
                    })
                }
            }
        }
        }
    }

    askResume?.let { (ep, r) ->
        ResumeDialog(
            point = r,
            onResume = { askResume = null; nav.push(Screen.Sources(d, ep, resumePercent = r.percent)) },
            onStartOver = { askResume = null; nav.push(Screen.Sources(d, ep, startOver = true)) },
            onDismiss = { askResume = null },
        )
    }
}

/** A resume point: an exact position from ValFlix, or a percent from Trakt/Simkl. */
data class ResumePoint(val positionMs: Long?, val percent: Float?) {
    fun label(): String = positionMs?.let { formatTime(it) } ?: "at ${percent?.toInt() ?: 0}%"
}

@Composable
internal fun ResumeDialog(point: ResumePoint, onResume: () -> Unit, onStartOver: () -> Unit, onDismiss: () -> Unit) {
    val l = LocalLayout.current
    val resumeFocus = remember { FocusRequester() }
    VfDialog(onDismiss) {
        Text("Pick up where you left off?", color = VF.Text, fontSize = l.pageTitle * 0.8f, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text(
            if (point.positionMs != null) "You stopped at ${formatTime(point.positionMs)}." else "You've watched about ${point.percent?.toInt() ?: 0}% of this.",
            color = VF.TextDim, fontSize = l.body,
        )
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton("Resume " + point.label(), Icons.Filled.PlayArrow, onClick = onResume, focusRequester = resumeFocus, primary = true)
            PillButton("Play from beginning", onClick = onStartOver)
        }
        RequestFocusOnce(resumeFocus)
    }
}

/** The page never follows focus by itself: each section moves it (see DetailsContent). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private val pageScrollsItself = object : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
}

/** Scrolls just enough to show the focused thing, and not at all when it's already on screen. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private val scrollOnlyAsNeeded = object : androidx.compose.foundation.gestures.BringIntoViewSpec {
    @Suppress("OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec: androidx.compose.animation.core.AnimationSpec<Float> get() = SmoothScroll.spec
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val trailing = offset + size
        return when {
            offset >= 0f && trailing <= containerSize -> 0f
            offset < 0f && trailing > containerSize -> 0f
            kotlin.math.abs(offset) < kotlin.math.abs(trailing - containerSize) -> offset
            else -> trailing - containerSize
        }
    }
}

@Composable
private fun EpisodeCard(
    ep: Episode,
    mark: WatchMark,
    upcoming: Upcoming? = null,
    /** In your debrid cloud: a cloud in the corner. */
    inCloud: Boolean = false,
    /** On one of your own servers. */
    onServers: List<com.adamsbuilds.valflix.servers.ServerKind> = emptyList(),
    onLongClick: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    onFocus: (() -> Unit)? = null,
    /** TV and tablet: just the picture and the EPISODE line; the title and plot show at the top of the page. */
    compact: Boolean = false,
    /** The show's own artwork, for an episode without a picture. */
    backdrop: String? = null,
    onClick: () -> Unit,
) {
    val l = LocalLayout.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Column(Modifier.width(l.episodeWidth)) {
        Focusable(onClick = onClick, interactionSource = interaction, onLongClick = onLongClick, focusRequester = focusRequester, onFocus = onFocus, modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)) { _ ->
            Box(Modifier.fillMaxSize().background(VF.Card)) {
                val url = Tmdb.img(ep.stillPath ?: backdrop, "w500")
                if (url != null) AsyncImage(url, ep.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(), alpha = if (ep.stillPath == null) 0.55f else 1f)
                if (upcoming != null) UpcomingOverlay(upcoming, dim = url != null) else WatchOverlay(mark)
                CloudBadge(inCloud)
                ServerBadge(onServers, place = if (inCloud) 1 else 0)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            androidx.compose.ui.text.buildAnnotatedString {
                append("EPISODE ${ep.number}")
                if (ep.runtime > 0) append("  ·  ${ep.runtime}m")
                // The air date, right of the runtime: when it aired, or (in ValFlix blue) when it airs.
                if (upcoming != null) {
                    append("  ·  ")
                    pushStyle(androidx.compose.ui.text.SpanStyle(color = VF.Accent))
                    append(upcoming.label())
                    pop()
                } else airedLabel(ep.airDate)?.let { append("  ·  $it") }
            },
            color = VF.TextFaint, fontSize = l.small, fontWeight = FontWeight.Bold, maxLines = 1,
        )
        if (!compact) {
            Text(ep.name, color = if (focused) Color.White else VF.TextDim, fontSize = l.cardTitle, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // The focused episode's description scrolls to show all of it.
            AutoScrollText(ep.overview, color = VF.TextFaint, fontSize = l.small, lineHeight = l.small * 1.3f, maxLines = 3, active = focused)
        }
    }
}

/** "2024-12-12" -> "DEC 12, 2024" (null without a date). */
private fun airedLabel(date: String): String? =
    runCatching { java.time.LocalDate.parse(date).format(java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy", java.util.Locale.US)).uppercase() }.getOrNull()

fun formatTime(ms: Long): String {
    val totalMin = ms / 60_000
    return if (totalMin >= 60) "%dh %02dm".format(totalMin / 60, totalMin % 60) else "${totalMin}m"
}

/** An episode that hasn't aired yet: when it airs (exact time from TVmaze, Trakt or Simkl, else TMDb's date), if known. */
data class Upcoming(val at: Long?, val date: String) {
    /** "FRI, DEC 12 · 8:00 PM", "FRI, DEC 12", or "AIR DATE TBA". */
    fun label(): String {
        val day = java.time.format.DateTimeFormatter.ofPattern("EEE, MMM d")
        val text = when {
            at != null -> {
                val local = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault())
                local.format(day) + "  ·  " + local.format(java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT))
            }
            date.isNotBlank() -> runCatching { java.time.LocalDate.parse(date).format(day) }.getOrDefault(date)
            else -> "Air date TBA"
        }
        return text.uppercase()
    }
}

/** Could this episode still be to come (worth asking for its exact time)? */
private fun mightBeUpcoming(ep: Episode, lastAired: com.adamsbuilds.valflix.tmdb.AirMark?): Boolean {
    if (ep.early) return false
    if (ep.airDate.isBlank()) return lastAired == null || ep.season > lastAired.season || (ep.season == lastAired.season && ep.number > lastAired.episode)
    val date = runCatching { java.time.LocalDate.parse(ep.airDate) }.getOrNull() ?: return false
    // A day either side: TMDb's date is the network's, which can be a day off from here.
    return !date.isBefore(java.time.LocalDate.now().minusDays(1))
}

/**
 * Whether an episode is still to come. An exact time decides it; without one, a TMDb date after today,
 * or no date at all for an episode past the show's latest aired one. (Picking it still looks for sources.)
 */
private fun upcomingFor(ep: Episode, times: Map<Pair<Int, Int>, Long>, lastAired: com.adamsbuilds.valflix.tmdb.AirMark?): Upcoming? {
    if (ep.early) return null
    times[ep.season to ep.number]?.takeIf { ep.airDate.isBlank() || com.adamsbuilds.valflix.accounts.AirTimes.sameDay(it, ep.airDate) }
        ?.let { at -> return if (at > System.currentTimeMillis()) Upcoming(at, ep.airDate) else null }
    if (ep.airDate.isBlank()) {
        val afterLast = lastAired == null || ep.season > lastAired.season || (ep.season == lastAired.season && ep.number > lastAired.episode)
        return if (afterLast) Upcoming(null, "") else null
    }
    val date = runCatching { java.time.LocalDate.parse(ep.airDate) }.getOrNull() ?: return null
    return if (date.isAfter(java.time.LocalDate.now())) Upcoming(null, ep.airDate) else null
}

/** Across an upcoming episode's card: UPCOMING and when it airs, over its picture dimmed (if it has one). */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.UpcomingOverlay(upcoming: Upcoming, dim: Boolean) {
    val l = LocalLayout.current
    if (dim) Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.6f)))
    Column(Modifier.align(Alignment.Center).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("UPCOMING", color = VF.Accent, fontSize = l.meta, fontWeight = FontWeight.Bold, maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(upcoming.label(), color = Color.White, fontSize = l.small, fontWeight = FontWeight.SemiBold, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/** The Settings switch a rating source falls under (RT's audience score has two names at MDBList). */
private fun ratingSwitch(source: String) = if (source == "tomatoesaudience") "popcorn" else source

/** A rating source's icon, picked by score where the set has two (fresh / rotten, full / spilt popcorn). */
private fun ratingIcon(r: com.adamsbuilds.valflix.accounts.Rating): Int? = when (ratingSwitch(r.source)) {
    "imdb" -> com.adamsbuilds.valflix.R.drawable.rating_imdb
    "tomatoes" -> if (r.value >= 60) com.adamsbuilds.valflix.R.drawable.rating_rtfresh else com.adamsbuilds.valflix.R.drawable.rating_rtrotten
    "popcorn" -> if (r.value >= 60) com.adamsbuilds.valflix.R.drawable.rating_popcorn else com.adamsbuilds.valflix.R.drawable.rating_popcorn_spilt
    "metacritic" -> com.adamsbuilds.valflix.R.drawable.rating_metacritic
    "letterboxd" -> com.adamsbuilds.valflix.R.drawable.rating_letterboxd
    "trakt" -> com.adamsbuilds.valflix.R.drawable.rating_trakt
    "tmdb" -> com.adamsbuilds.valflix.R.drawable.rating_tmdb
    "mdblist" -> com.adamsbuilds.valflix.R.drawable.rating_mdblist
    "rogerebert" -> com.adamsbuilds.valflix.R.drawable.rating_rogerebert
    "myanimelist" -> com.adamsbuilds.valflix.R.drawable.rating_myanimelist
    else -> null
}

/** One rating: the source's icon, then its score ("7.8", "92%"). Falls back to the name if there's no icon. */
@Composable
private fun RatingChip(r: com.adamsbuilds.valflix.accounts.Rating) {
    val l = LocalLayout.current
    val h = if (l.isPhone) 18.dp else 22.dp
    Row(verticalAlignment = Alignment.CenterVertically) {
        val icon = ratingIcon(r)
        if (icon != null) {
            androidx.compose.foundation.Image(
                painter = androidx.compose.ui.res.painterResource(icon), contentDescription = r.label,
                contentScale = ContentScale.Fit,
                // IMDb's badge is wider than tall (104×64); the rest are square.
                modifier = Modifier.height(h).width(if (ratingSwitch(r.source) == "imdb") h * 1.625f else h),
            )
            Spacer(Modifier.width(6.dp))
            Text(r.text, color = VF.Text, fontSize = l.meta, fontWeight = FontWeight.SemiBold, maxLines = 1)
        } else {
            Text("${r.label} ${r.text}", color = VF.Text, fontSize = l.meta, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

/** A season button's label: "Specials" for season 0, otherwise "Season N". */
private fun seasonLabel(number: Int): String = if (number == 0) "Specials" else "Season $number"

/**
 * TMDb's name for a season when it's a real title ("The Cuckoo's Calling", "Murder House"): shown above
 * its episodes. Null when it only repeats the number ("Season 2", "Series 2", "Staffel 2") or is blank.
 */
internal fun seasonTitle(s: com.adamsbuilds.valflix.tmdb.SeasonInfo): String? {
    val name = s.name.trim()
    if (name.isEmpty() || name.equals("Specials", true)) return null
    if (Regex("""^\D*?\s*0*${s.number}\s*$""").matches(name)) return null
    return name
}
