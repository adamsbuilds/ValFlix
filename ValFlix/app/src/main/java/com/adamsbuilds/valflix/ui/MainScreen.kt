package com.adamsbuilds.valflix.ui

import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Shelf
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.foundation.layout.BoxScope
import coil.request.ImageRequest
import coil.imageLoader
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/** The tabs by key, with their names; Anime shows only while it's switched on in Settings. */
private val TAB_NAMES = linkedMapOf(
    "home" to "Home", "movies" to "Movies", "tv" to "TV Shows", "anime" to "Anime",
    "library" to "Library", "search" to "Search", "settings" to "Settings",
)

fun tabKeys(showAnime: Boolean): List<String> = TAB_NAMES.keys.filter { it != "anime" || showAnime }

/** Bottom edge of the tab bar; page content starts below it. */
val Layout.barBottom: Dp get() = topInset + if (isPhone) 58.dp else safeV + 46.dp

/** Where the rows start on Home/Movies/TV on a TV; everything above is the hero. (Touch screens have no hero.) */
val Layout.rowsTop: Dp get() = if (isPhone) barBottom + 190.dp else screenH * 0.47f

@Composable
fun MainScreen() {
    val graph = LocalContext.current.graph
    val prefsVersion by graph.prefs.version.collectAsState()
    val keys = tabKeys(graph.prefs.animeTab)
    var tabKey by rememberSaveable { mutableStateOf("home") }
    // The Anime tab was switched off while open: back to Home.
    LaunchedEffect(keys) { if (tabKey !in keys) tabKey = "home" }
    val tab = keys.indexOf(tabKey).coerceAtLeast(0)
    // Voice search / "search for … on ValFlix": go to the Search tab (it picks the request up).
    val launch = com.adamsbuilds.valflix.tv.Launch.request
    LaunchedEffect(launch) { if (launch is com.adamsbuilds.valflix.tv.LaunchRequest.Search) tabKey = "search" }
    var grabbedInitialFocus by rememberSaveable { mutableStateOf(false) }

    // TV: Back goes up to the menu, onto the tab you're in. It never exits: holding Back asks to exit instead,
    // and pressing Back again up there says so.
    // Phones and tablets (no long-press Back there): Back goes to Home, then on Home a second press within
    // two seconds exits, with a "Press back again to exit" message after the first.
    val tabFocus = remember(keys.size) { List(keys.size) { FocusRequester() } }
    val tvLayout = LocalLayout.current.isTv
    val context = LocalContext.current
    var lastBack by remember { mutableStateOf(0L) }
    var onTabs by remember { mutableStateOf(false) }
    var exitHint by remember { mutableStateOf<android.widget.Toast?>(null) }
    BackHandler {
        when {
            tvLayout && onTabs -> {
                exitHint?.cancel()
                exitHint = android.widget.Toast.makeText(context, "Hold Back to exit", android.widget.Toast.LENGTH_SHORT).also { it.show() }
            }
            tvLayout -> runCatching { tabFocus[tab].requestFocus() }
            tabKey != "home" -> { tabKey = "home"; lastBack = 0L }
            android.os.SystemClock.elapsedRealtime() - lastBack < 2000L -> (context as? android.app.Activity)?.finish()
            else -> {
                lastBack = android.os.SystemClock.elapsedRealtime()
                android.widget.Toast.makeText(context, "Press back again to exit", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Trakt turned this device's sign-in down: say so once (rows would just be empty otherwise).
    LaunchedEffect(Unit) {
        graph.trakt.rejectedNow.collect { bad ->
            if (bad && !SignInNotes.traktTold) {
                SignInNotes.traktTold = true
                android.widget.Toast.makeText(context, "Trakt isn't accepting this device's sign-in anymore. Link Trakt again in Settings › Accounts.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    // Scrape debrid cloud: read your clouds once, so what's in them gets its cloud mark.
    LaunchedEffect(Unit) { graph.sources.cloud.refreshMarks(graph.tmdb); graph.servers.refresh() }

    // A service ended its sign-in, so it was unlinked: say so once, then it's done with.
    LaunchedEffect(Unit) {
        com.adamsbuilds.valflix.accounts.SignIn.alerts.collect { gone ->
            gone.forEach { name ->
                android.widget.Toast.makeText(context, "$name's sign-in ended, so it was unlinked. Link $name again in Settings › Accounts.", android.widget.Toast.LENGTH_LONG).show()
            }
            if (gone.isNotEmpty()) com.adamsbuilds.valflix.accounts.SignIn.alerts.value = emptySet()
        }
    }

    // Settings just arrived from another device: link the sign-ins that couldn't come across.
    RelinkAfterTransfer()

    Box(Modifier.fillMaxSize()) {
        val hasKey = remember(prefsVersion) { graph.tmdb.hasKey }
        when {
            !hasKey && tabKey != "settings" -> Welcome(onOpenSettings = { tabKey = "settings" })
            tabKey == "home" -> BrowseTab("home", grabFocus = !grabbedInitialFocus, onGrabbed = { grabbedInitialFocus = true })
            tabKey == "movies" || tabKey == "tv" || tabKey == "anime" -> BrowseTab(tabKey)
            tabKey == "library" -> LibraryTab()
            tabKey == "search" -> SearchTab()
            else -> SettingsTab()
        }
        TopTabs(tab, keys.map { TAB_NAMES.getValue(it) }, tabFocus, onFocused = { onTabs = it }) { tabKey = keys[it] }
        if (tvLayout && remember(prefsVersion) { graph.prefs.clock }) TabClock()
    }
}

/** The time, level with the tabs at the right edge. */
@Composable
fun BoxScope.TabClock() {
    val l = LocalLayout.current
    Clock(Modifier.align(Alignment.TopEnd).padding(top = l.topInset + l.safeV + 4.dp, end = l.edge))
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun TopTabs(
    selected: Int,
    labels: List<String> = tabKeys(showAnime = true).map { TAB_NAMES.getValue(it) },
    focus: List<FocusRequester>? = null,
    /** Whether one of the tabs has the focus. */
    onFocused: (Boolean) -> Unit = {},
    onSelect: (Int) -> Unit,
) {
    val l = LocalLayout.current
    val scroll = rememberScrollState()
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = l.topInset + if (l.isPhone) 10.dp else l.safeV)
            .then(if (l.isPhone) Modifier.horizontalScroll(scroll) else Modifier),
        horizontalArrangement = if (l.isPhone) Arrangement.Start else Arrangement.Center,
    ) {
        if (l.isPhone) Spacer(Modifier.width(l.edge))
        val tabFocus = focus ?: remember(labels.size) { List(labels.size) { FocusRequester() } }
        val current by rememberUpdatedState(selected)
        Row(
            Modifier
                // Coming up from the page always lands on the tab you're in, never the nearest one
                // (which switched you to Home when the first card sat under it).
                .onFocusChanged { onFocused(it.hasFocus) }
                .focusProperties { enter = { tabFocus[current] } }
                .focusGroup()
                .clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.45f)).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            labels.forEachIndexed { i, label ->
                Focusable(
                    // Nothing above the tabs: Up stays put.
                    modifier = Modifier.focusProperties { up = FocusRequester.Cancel },
                    focusRequester = tabFocus[i],
                    onClick = { onSelect(i) },
                    onFocus = { if (i != selected) onSelect(i) },
                    shape = RoundedCornerShape(50),
                    scale = 1.05f,
                    ring = false,
                ) { focused ->
                    val bg = when {
                        focused -> Color.White
                        i == selected -> Color.White.copy(alpha = 0.2f)
                        else -> Color.Transparent
                    }
                    Text(
                        label,
                        color = if (focused) Color.Black else if (i == selected) Color.White else VF.TextDim,
                        fontSize = l.tab,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.background(bg).padding(horizontal = 16.dp, vertical = 7.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Welcome(onOpenSettings: () -> Unit) {
    val l = LocalLayout.current
    val fr = remember { FocusRequester() }
    Box(Modifier.fillMaxSize().background(VF.Bg), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(horizontal = l.edge).widthIn(max = 560.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Welcome to ValFlix", color = VF.Text, fontSize = l.heroTitle, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Text(
                "ValFlix couldn't load its built-in TMDb key. Add your own free TMDb key under Settings › Accounts.",
                color = VF.TextDim, fontSize = l.body,
            )
            Spacer(Modifier.height(22.dp))
            PillButton("Open Settings", onClick = onOpenSettings, focusRequester = fr, primary = true)
            RequestFocusOnce(fr)
        }
    }
}

@Composable
private fun BrowseTab(key: String, grabFocus: Boolean = false, onGrabbed: () -> Unit = {}) {
    val context = LocalContext.current
    val graph = context.graph
    val nav = LocalNav.current
    var shelves by remember(key) { mutableStateOf<List<Shelf>?>(null) }
    var hero by remember(key) { mutableStateOf<MediaItem?>(null) }
    // What the info panel shows: the focused title once its details and logo are in (or after a short
    // wait), so the panel changes once, with a fade, instead of the logo popping in after the text.
    var heroInfo by remember(key) { mutableStateOf<HeroInfo?>(null) }
    var restoreKey by rememberSaveable(key) { mutableStateOf<String?>(null) }
    // The row you opened it from: coming back returns there, not to the same title in another row.
    var restoreRow by rememberSaveable(key) { mutableStateOf<String?>(null) }
    // Focus goes back to that card once per return, never again while you move around.
    var restoreDone by rememberSaveable(key) { mutableStateOf(false) }
    // Where that card sat in its row, and the row's first card on screen, so the row comes back as it was.
    var restoreIndex by rememberSaveable(key) { mutableStateOf(-1) }
    var restoreFirstVisible by rememberSaveable(key) { mutableStateOf(-1) }
    // One scroll position per tab. Movies, TV Shows and Anime are the same page with a different key, so an
    // unkeyed one carried Movies' scroll over to TV Shows: it opened part-way down, on Trending, with
    // Next Episode and Recently Watched above the top of the screen, looking as if they weren't there.
    val listState = rememberSaveable(key, saver = androidx.compose.foundation.lazy.LazyListState.Saver) {
        androidx.compose.foundation.lazy.LazyListState()
    }
    val firstFocus = remember(key) { FocusRequester() }
    val restoreScope = rememberCoroutineScope()
    val tvLayout = LocalLayout.current.isTv
    // The row and place of the card focus is on, kept as you move, so a reload can put focus back there.
    var focusRow by remember(key) { mutableStateOf<String?>(null) }
    var focusIndex by remember(key) { mutableStateOf(-1) }

    // Changes made elsewhere (the service's website, another device) show up without leaving the page: while
    // ValFlix is on screen it asks the watch provider "anything changed?" every 5 minutes, and on coming back
    // after a minute or more away. Not on opening a page: that loads your rows anyway, and a reload landing
    // while the page is still settling moved focus about. The rows reload (quietly, focus kept) only on a yes.
    // The cloud marks on cards are read again at the same times (each debrid's cloud at most every 5
    // minutes), so something deleted on the debrid's site loses its mark without restarting ValFlix.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(key) {
        var leftAt = 0L
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            try {
                if (leftAt > 0 && System.currentTimeMillis() - leftAt >= 60_000L) {
                    graph.sources.cloud.refreshMarks(graph.tmdb)
                    graph.servers.refresh()
                    if (graph.watch.changedElsewhere()) Rows.invalidatePersonal()
                }
                while (true) {
                    delay(5 * 60_000L)
                    graph.sources.cloud.refreshMarks(graph.tmdb)
                    graph.servers.refresh()
                    if (graph.watch.changedElsewhere()) Rows.invalidatePersonal()
                }
            } finally {
                leftAt = System.currentTimeMillis()
            }
        }
    }
    // Set once the page's first load is complete: a reload before then is just a fresh load, not a return to a card.
    var loadedOnce by remember(key) { mutableStateOf(false) }

    LaunchedEffect(key, Rows.version) {
        launch { graph.watch.refresh() }
        // Reloaded while the page is up (something changed, e.g. from a long-press menu): the rows swap in
        // all at once, keeping you where you are (see below), so the page doesn't jump back to the start.
        val reloading = loadedOnce && shelves != null
        val midReturn = restoreKey != null && !restoreDone
        // Rows show as they come in, except when coming back to a card or reloading: then the page waits
        // for all of them (mostly cached by then), so the rows don't shift under the card that has focus.
        val returning = (restoreKey != null && !restoreDone) || reloading
        // Just back from the player: wait for the watched update under way, so the rows load once.
        Rows.awaitPlaybackUpdate()
        val loaded = Rows.loadEach(graph, Section.of(key)) { partial ->
            if (!returning) {
                shelves = partial
                // (Not while the first row is still loading: the page would open on another row's title.)
                if (hero == null && partial.firstOrNull()?.waiting != true) hero = partial.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()
            }
        }
        var swapped = loaded
        // Where you are is taken now, when the rows swap, not when the reload began: you may have moved on
        // since (a mark's refresh comes 5 seconds later, while you're still scrolling the row).
        val row = focusRow
        val card = hero
        val old = shelves
        if (reloading && tvLayout && !midReturn && row != null && card != null && old != null) {
            val oldShelf = old.firstOrNull { it.title == row }
            val newShelf = loaded.firstOrNull { it.title == row }
            val newItems = newShelf?.let { it.feed?.items ?: it.items }.orEmpty()
            when {
                // Still there: its card stays put (cards are kept by title), so focus is left alone.
                newItems.any { it.key() == card.key() } -> Unit
                // An endless row you'd scrolled past its first batch: the reload only has that first batch,
                // so the row you're in is kept as it was (it catches up next time) rather than cut short under you,
                // less anything dropped from the long-press menu (Continue Watching and friends), which goes now.
                oldShelf?.feed != null && newShelf != null && focusIndex >= newItems.size -> {
                    val feed = oldShelf.feed
                    if (oldShelf.direct) feed.items.removeAll { graph.providers.drops.droppedAt(it.type, it.id) != null }
                    swapped = loaded.map { if (it.title == row) oldShelf else it }
                    if (feed.items.isNotEmpty() && feed.items.none { it.key() == card.key() }) {
                        val at = focusIndex.coerceAtMost(feed.items.lastIndex)
                        restoreKey = feed.items[at].key(); restoreRow = row
                        restoreIndex = at; restoreFirstVisible = -1; restoreDone = false
                    }
                }
                // Gone (cleared from Continue Watching, say): focus goes to the card now in its place.
                newShelf != null && newItems.isNotEmpty() -> {
                    restoreKey = card.key(); restoreRow = row
                    restoreIndex = focusIndex; restoreFirstVisible = -1; restoreDone = false
                }
                // The whole row went (its last card was marked watched): focus goes to the row that took its
                // place, or the one above if it was the last, instead of the same title in another row far away.
                else -> {
                    fun showing(list: List<com.adamsbuilds.valflix.tmdb.Shelf>) = list.filter { it.items.isNotEmpty() || !it.lists.isNullOrEmpty() }
                    val was = showing(old).indexOfFirst { it.title == row }.coerceAtLeast(0)
                    val now = showing(loaded)
                    val near = now.getOrNull(was) ?: now.getOrNull(was - 1)
                    val nearKey = near?.items?.firstOrNull()?.key() ?: near?.lists?.firstOrNull()?.let { "list:${it.user}/${it.id}" }
                    if (near != null && nearKey != null) {
                        restoreKey = nearKey; restoreRow = near.title
                        restoreIndex = 0; restoreFirstVisible = -1; restoreDone = false
                    }
                }
            }
        }
        shelves = swapped
        loadedOnce = true
        // Coming back: the info panel and background start on the card you left from (not the first
        // row's first card), so there's no flash of another title's backdrop as the page fades in.
        if (hero == null && returning) hero = returnCard(loaded, restoreKey, restoreRow, restoreIndex)
        if (hero == null) hero = loaded.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()
        // A reload's card may be gone (cleared from Continue Watching and its row now empty): don't keep waiting for it.
        if (reloading && restoreKey != null && !restoreDone) launch { delay(1_500); if (!restoreDone) restoreDone = true }
    }
    // Hide from Home: the title's card leaves the browse and recommendation rows on screen at once, without
    // loading them again. If focus was on it, the card now in its place takes focus.
    var hiddenSeen by remember(key) { mutableStateOf(Rows.hiddenVersion) }
    LaunchedEffect(key, Rows.hiddenVersion) {
        if (Rows.hiddenVersion == hiddenSeen) return@LaunchedEffect
        hiddenSeen = Rows.hiddenVersion
        delay(250) // the menu closes first
        val hidden = graph.prefs.hiddenTitles.toSet()
        val row = focusRow
        val card = hero?.key()
        val list = shelves ?: return@LaunchedEffect
        val after = list.map { s ->
            if (!s.hideable) return@map s
            s.feed?.items?.removeAll { it.key() in hidden }
            s.copy(items = s.items.filter { it.key() !in hidden })
        }
        val left = after.firstOrNull { it.title == row && it.hideable }?.let { it.feed?.items ?: it.items }
        if (tvLayout && card != null && card in hidden && !left.isNullOrEmpty()) {
            val at = focusIndex.coerceIn(0, left.lastIndex)
            restoreKey = left[at].key(); restoreRow = row
            restoreIndex = at; restoreFirstVisible = -1; restoreDone = false
        }
        shelves = after
        com.adamsbuilds.valflix.core.AppLog.i("rows", "hidden from Home: its card taken out of the rows on screen")
    }
    // Logo, runtime and genres for the hero once focus rests on an item (TV only; touch screens have no hero).
    // Keyed by the card's episode too: the same show's episode card in another row (Next Episode below
    // Recently Watched) is a different card for the panel.
    LaunchedEffect(hero?.let { it.key() + "|" + it.subtitle }, tvLayout) {
        if (!tvLayout) return@LaunchedEffect
        val item = hero ?: return@LaunchedEffect
        val epCode = episodeOfCard(item)
        val epKey = epCode?.let { (s, e) -> "${item.id}:$s:$e" }
        if (heroInfo == null) heroInfo = HeroInfo(item, null, epKey?.let { heroEpisodes[it] })
        delay(200)
        val loading = async {
            graph.tmdb.details(item.type, item.id)?.also { d ->
                Tmdb.img(d.logoPath, "w500")?.let { url ->
                    runCatching { context.imageLoader.execute(ImageRequest.Builder(context).data(url).build()) }
                }
            }
        }
        // A card about one episode: that episode's title, plot and score (TMDb's season, kept an hour).
        val epLoading = epCode?.let { (s, e) ->
            async {
                epKey?.let { heroEpisodes[it] }
                    ?: runCatching { graph.tmdb.season(item.id, s) }.getOrNull()?.firstOrNull { it.number == e }
                        ?.also { ep -> epKey?.let { heroEpisodes[it] = ep } }
            }
        }
        // Wait a little for the details and logo; a slow answer doesn't hold the panel on the old title.
        val d = withTimeoutOrNull(500) { loading.await() }
        val ep = epLoading?.let { withTimeoutOrNull(300) { it.await() } }
        heroInfo = HeroInfo(item, d, ep)
        if (d == null || (epLoading != null && ep == null)) heroInfo = HeroInfo(item, d ?: loading.await(), ep ?: epLoading?.await())
    }
    // (If you've gone down to another row by then, you stay there.)
    if (grabFocus && !shelves.isNullOrEmpty() && restoreKey == null) {
        LaunchedEffect(Unit) {
            delay(150)
            if (focusRow == null) runCatching { firstFocus.requestFocus() }
            onGrabbed()
        }
    }

    // Back from a title: the page stays hidden while it puts itself back (row to the top, row scrolled,
    // focus on the card), then fades in already in place, so the jump isn't seen. Shown anyway after 1.5 s.
    var revealed by remember(key) { mutableStateOf(!(restoreKey != null && !restoreDone)) }
    // Revealed once focus is back on the card and its backdrop, logo and details are in (at most 0.7 s more).
    LaunchedEffect(restoreDone) {
        if (!restoreDone || revealed) return@LaunchedEffect
        withTimeoutOrNull(700) {
            androidx.compose.runtime.snapshotFlow { heroInfo?.let { it.details != null && it.item.key() == hero?.key() } == true }
                .first { it }
        }
        revealed = true
    }
    LaunchedEffect(shelves != null) {
        if (shelves != null && !revealed) { delay(1500); revealed = true }
    }
    val pageAlpha by androidx.compose.animation.core.animateFloatAsState(
        if (revealed) 1f else 0f, androidx.compose.animation.core.tween(if (revealed) 200 else 0), label = "returnFade",
    )

    Box(Modifier.graphicsLayer { alpha = pageAlpha }) {
    HomeLayout(
        shelves = shelves,
        hero = hero,
        heroInfo = heroInfo,
        onFocus = { hero = it },
        onFocusAt = { row, index -> focusRow = row; focusIndex = index },
        onClick = { restoreKey = it.key(); restoreDone = false; nav.open(it) },
        onDirectClick = { restoreKey = it.key(); restoreDone = false; QuickPlay.start(context, nav, it) },
        onCloudClick = { item, cloud -> restoreKey = item.key(); restoreDone = false; QuickPlay.start(context, nav, item, cloud) },
        onRowClick = { restoreRow = it },
        onPicked = { index, firstVisible -> restoreIndex = index; restoreFirstVisible = firstVisible },
        restoreIndex = restoreIndex,
        restoreFirstVisible = restoreFirstVisible,
        restoreKey = if (restoreDone) null else restoreKey,
        onRestored = {
            restoreDone = true
            // A moment later, where focus is (the info panel follows the focused card): shows if something took it away.
            // The card focus went back to (the info panel follows it): the same title, or the one now in its place.
            val wanted = hero?.key()
            restoreScope.launch {
                delay(800)
                com.adamsbuilds.valflix.core.AppLog.i("nav", "back: 0.8 s later the focused card is \"${hero?.title}\"" + if (hero?.key() == wanted) " (still there)" else " (moved away)")
            }
        },
        restoreRow = restoreRow,
        firstFocus = firstFocus,
        listState = listState,
        onListClick = { list ->
            restoreKey = "list:${list.user}/${list.id}"
            restoreDone = false
            restoreIndex = -1
            nav.push(Screen.Grid(listTitle(list), listPath(list)))
        },
    )
    }
}

/** The card a return goes back to: the same title in its row (or anywhere), or the one now in its place. */
private fun returnCard(shelves: List<Shelf>, key: String?, row: String?, index: Int): MediaItem? {
    if (key == null) return null
    val inRow = shelves.firstOrNull { it.title == row }
    inRow?.let { r -> (r.feed?.items ?: r.items).firstOrNull { it.key() == key }?.let { return it } }
    shelves.forEach { r -> r.items.firstOrNull { it.key() == key }?.let { return it } }
    val cards = inRow?.let { it.feed?.items ?: it.items }.orEmpty()
    return if (index >= 0 && cards.isNotEmpty()) cards[index.coerceAtMost(cards.lastIndex)] else null
}

/** Stateless Home/Movies/TV page: backdrop, hero info, then rows (just rows on phones and tablets). */
@OptIn(ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun HomeLayout(
    shelves: List<Shelf>?,
    hero: MediaItem?,
    /** What the info panel shows (it follows [hero] once that title's details are in). */
    heroInfo: HeroInfo?,
    onFocus: (MediaItem) -> Unit,
    onClick: (MediaItem) -> Unit,
    /** Focus moved to a card: its row and its place in that row. */
    onFocusAt: (row: String, index: Int) -> Unit = { _, _ -> },
    restoreKey: String? = null,
    firstFocus: FocusRequester? = null,
    listState: LazyListState = rememberLazyListState(),
    onRowClick: (String) -> Unit = {},
    restoreRow: String? = null,
    /** A Trakt list tile was picked (opens the list). */
    onListClick: (com.adamsbuilds.valflix.accounts.TraktList) -> Unit = {},
    /** A card in a row that goes straight to sources. */
    onDirectClick: (MediaItem) -> Unit = onClick,
    onCloudClick: (MediaItem, String) -> Unit = { item, _ -> onClick(item) },
    /** Focus is back on the [restoreKey] card. */
    onRestored: () -> Unit = {},
    /** A card was picked: its place in its row and that row's first card on screen. */
    onPicked: (index: Int, firstVisible: Int) -> Unit = { _, _ -> },
    restoreIndex: Int = -1,
    restoreFirstVisible: Int = -1,
) {
    val l = LocalLayout.current
    val scope = rememberCoroutineScope()
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    // Phones and tablets: just rows. The hero follows remote focus, which a touch screen doesn't have,
    // so there it would only ever show the first item.
    val showHero = l.isTv
    Box(Modifier.fillMaxSize()) {
        if (showHero) {
            // The background changes with the logo and plot, once focus rests on a title (holding
            // left/right through a row doesn't load every backdrop on the way).
            val settled = heroInfo?.item ?: hero
            Crossfade(targetState = settled?.backdropPath, animationSpec = tween(400), label = "heroBg") { path ->
                BackdropLayer(Tmdb.img(path, if (l.isPhone) "w780" else "w1280"))
            }
        }
        if (shelves == null) {
            Loading(Modifier.align(Alignment.Center))
            return@Box
        }
        Column(Modifier.fillMaxSize()) {
            Spacer(Modifier.height(l.barBottom))
            if (showHero) Hero(heroInfo, Modifier.fillMaxWidth().height(l.rowsTop - l.barBottom))
            else Spacer(Modifier.height(if (l.isPhone) 4.dp else 12.dp))
            val rowSpec = LocalBringIntoViewSpec.current
            // The page itself never scrolls to follow focus: when a row takes focus it's put exactly where
            // the first row sits (its top at the top of the list), so no sliver of the row above shows.
            CompositionLocalProvider(LocalBringIntoViewSpec provides noAutoScroll) {
                val rows = shelves.distinctBy { it.title }
                // Each row's first card, and whether it currently exists on the page.
                // Kept as rows arrive (they show as they load), so a row's requester never changes under it.
                val firstCards = remember { HashMap<String, FocusRequester>() }
                val firstOnPage = remember { mutableStateMapOf<String, Boolean>() }
                fun firstCardOf(index: Int): FocusRequester =
                    if (index == 0 && firstFocus != null) firstFocus else firstCards.getOrPut(rows[index].title) { FocusRequester() }
                // You're on a row that's still loading ([heldOn], and its place on the page): when its cards come in, focus goes
                // to the first. If nothing came and the row went, to the one now in its place.
                val latest by rememberUpdatedState(rows)
                var heldOn by remember { mutableStateOf<String?>(null) }
                var heldAt by remember { mutableStateOf(0) }
                LaunchedEffect(rows) {
                    val held = heldOn ?: return@LaunchedEffect
                    val at = rows.indexOfFirst { it.title == held }
                    if (rows.isEmpty() || (at >= 0 && rows[at].waiting)) return@LaunchedEffect
                    val to = if (at >= 0) at else heldAt.coerceIn(0, rows.lastIndex)
                    var frames = 0
                    while (frames++ < 60) {
                        if (firstOnPage[rows[to].title] == true && runCatching { firstCardOf(to).requestFocus() }.isSuccess) break
                        withFrameNanos { }
                    }
                    if (heldOn == held) heldOn = null
                }
                // Up/Down always goes to the very next row's first card, even when that row is short.
                // Left to itself, Android TV prefers a card straight above, which skipped short rows.
                fun goToRow(index: Int, up: Boolean) {
                    val title = rows[index].title
                    val target = firstCardOf(index)
                    // The card is already built (on screen or just off it): focus it in this same key press.
                    if (firstOnPage[title] == true && runCatching { target.requestFocus() }.isSuccess) return
                    // Otherwise glide toward it (rows are about the same height, so the visible ones say how far)
                    // and focus its first card as soon as it's built; focusing it then settles the glide exactly.
                    // This used to jump straight there, which is why moving up looked jerky and down didn't:
                    // the row above has usually left the page, the row below hasn't.
                    scope.launch {
                        val vis = listState.layoutInfo.visibleItemsInfo
                        val first = listState.firstVisibleItemIndex
                        if (vis.isEmpty() || kotlin.math.abs(first - index) > 3) listState.scrollToItem(index)
                        else {
                            val avg = vis.map { it.size }.average().toFloat()
                            val distance = (index - first) * avg - listState.firstVisibleItemScrollOffset
                            launch { listState.glideBy(distance) }
                        }
                        var frames = 0
                        while (firstOnPage[title] != true && frames++ < 30) withFrameNanos { }
                        val moved = firstOnPage[title] == true && runCatching { target.requestFocus() }.isSuccess
                        // Never leave you stuck: if the row still isn't ready, do an ordinary move instead.
                        if (!moved) focusManager.moveFocus(if (up) FocusDirection.Up else FocusDirection.Down)
                    }
                }
                // Back from a title: bring its row to the top (where a focused row always sits) first.
                LaunchedEffect(restoreKey, rows.size) {
                    if (restoreKey == null) return@LaunchedEffect
                    val at = rows.indexOfFirst { it.title == restoreRow }.takeIf { it >= 0 }
                        ?: rows.indexOfFirst { r -> r.items.any { it.key() == restoreKey } || r.lists.orEmpty().any { "list:${it.user}/${it.id}" == restoreKey } }
                    if (at >= 0 && listState.firstVisibleItemIndex != at) listState.scrollToItem(at)
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().wheelByRow(listState, rows.size, scope)
                        // Down from the tabs, with the page at its top: always the first row, even when it's short or still
                        // loading. Left to itself Android TV takes the card straight below the tab, which can be a row further down.
                        .focusProperties {
                            enter = { d ->
                                if (d == FocusDirection.Down && listState.firstVisibleItemIndex == 0 && rows.isNotEmpty() && firstOnPage[rows[0].title] == true) firstCardOf(0)
                                else FocusRequester.Default
                            }
                        }
                        .focusGroup(),
                    // TV: room below so the last row can pin to the top. Touch: just a little space at the end.
                    contentPadding = PaddingValues(bottom = if (showHero) l.screenH * 0.5f else 24.dp),
                ) {
                    itemsIndexed(rows, key = { _, it -> it.title }) { index, shelf ->
                        val onVerticalKey: (Boolean) -> Boolean = { up ->
                            val target = if (up) index - 1 else index + 1
                            when {
                                target < 0 -> false // up from the first row: on to the tabs
                                target > rows.lastIndex -> true // nothing below the last row
                                else -> { goToRow(target, up); true }
                            }
                        }
                        // Cards inside a row scroll normally; only the rows themselves pin to the top.
                        CompositionLocalProvider(LocalBringIntoViewSpec provides rowSpec) {
                            Box(Modifier.onFocusChanged { f ->
                                if (f.hasFocus) scope.launch { listState.smoothScrollToItem(index) }
                                // You left it yourself. (When its cards come in it loses focus too, and that's taken care of above.)
                                else if (heldOn == shelf.title && latest.any { it.title == shelf.title && it.waiting }) heldOn = null
                            }) {
                            if (shelf.waiting) WaitingRow(shelf.title, shelf.landscape, firstCardOf(index), { heldOn = shelf.title; heldAt = index },
                                { firstOnPage[shelf.title] = it }, onVerticalKey)
                            else ShelfRow(
                                title = shelf.title,
                                items = shelf.items,
                                feed = shelf.feed,
                                onClick = {
                                    onRowClick(shelf.title)
                                    when {
                                        shelf.direct -> onDirectClick(it)
                                        // A cloud row: a movie's copy plays straight away (an unmatched file already does), a show opens its page.
                                        shelf.cloud != null && it.id > 0 -> onCloudClick(it, shelf.cloud)
                                        else -> onClick(it)
                                    }
                                },
                                onFocus = { item ->
                                    onFocus(item)
                                    onFocusAt(shelf.title, (shelf.feed?.items ?: shelf.items).indexOfFirst { it.key() == item.key() })
                                },
                                direct = shelf.direct,
                                cloud = shelf.cloud,
                                sortKey = shelf.sortKey,
                                restoreKey = if (restoreRow == null || restoreRow == shelf.title) restoreKey else null,
                                firstFocus = firstCardOf(index),
                                posters = if (shelf.landscape && LocalContext.current.graph.prefs.progressRowsLandscape) false else null,
                                lists = shelf.lists,
                                onListClick = { list -> onRowClick(shelf.title); onListClick(list) },
                                onFirstCardAttached = { firstOnPage[shelf.title] = it },
                                onRestored = onRestored,
                                onPicked = onPicked,
                                restoreIndex = if (restoreRow == shelf.title) restoreIndex else -1,
                                restoreFirstVisible = if (restoreRow == shelf.title) restoreFirstVisible else -1,
                                onVerticalKey = onVerticalKey,
                            )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal val noAutoScroll = object : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
}

/** Episodes already shown in the info panel, so coming back to a card shows its episode at once. */
private val heroEpisodes = java.util.concurrent.ConcurrentHashMap<String, com.adamsbuilds.valflix.tmdb.Episode>()

/**
 * A title for the info panel, with its details once they're in; for a card about one episode (Continue
 * Watching, Next Episode), that episode too, so the panel shows its title, plot and TMDb score.
 */
data class HeroInfo(val item: MediaItem, val details: Details?, val episode: com.adamsbuilds.valflix.tmdb.Episode? = null)

/** A row that's still loading: its name and the outline of its cards, the first of which takes focus like a card. */
@Composable
private fun WaitingRow(title: String, landscape: Boolean, focus: FocusRequester, onFocus: () -> Unit, onAttached: (Boolean) -> Unit, onVerticalKey: (Boolean) -> Boolean) {
    val l = LocalLayout.current
    val posters = if (landscape && LocalContext.current.graph.prefs.progressRowsLandscape) false else l.posters
    val size = if (posters) Modifier.width(l.posterWidth).aspectRatio(2f / 3f) else Modifier.width(l.cardWidth).aspectRatio(16f / 9f)
    androidx.compose.runtime.DisposableEffect(Unit) { onAttached(true); onDispose { onAttached(false) } }
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
        Text(title, color = VF.Text, fontSize = l.rowTitle, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = l.edge, top = 4.dp))
        Row(
            Modifier.padding(horizontal = l.edge, vertical = 12.dp).onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) false else when (e.key) {
                    Key.DirectionUp -> onVerticalKey(true)
                    Key.DirectionDown -> onVerticalKey(false)
                    Key.DirectionLeft, Key.DirectionRight -> true // nothing beside it yet
                    else -> false
                }
            },
            horizontalArrangement = Arrangement.spacedBy(l.gap),
        ) {
            Focusable(onClick = {}, modifier = size, focusRequester = focus, onFocus = onFocus) {
                Box(Modifier.fillMaxSize().background(VF.Card), contentAlignment = Alignment.Center) { Loading() }
            }
            repeat(if (l.isPhone) 1 else 2) { Box(size.clip(RoundedCornerShape(10.dp)).background(VF.Card.copy(alpha = 0.5f))) }
        }
        // The line under the cards.
        Text("", fontSize = l.small)
    }
}

/** Title area above the rows: logo, info line and description, fading from one title to the next. */
@Composable
fun Hero(info: HeroInfo?, modifier: Modifier) {
    val l = LocalLayout.current
    Crossfade(targetState = info, animationSpec = tween(250), label = "heroInfo", modifier = modifier.clipToBounds().padding(horizontal = l.edge)) { shown ->
        Box(Modifier.fillMaxSize()) {
            if (shown != null) HeroBody(shown.item, shown.details, shown.episode)
        }
    }
}

@Composable
private fun BoxScope.HeroBody(item: MediaItem, details: Details?, episode: com.adamsbuilds.valflix.tmdb.Episode? = null) {
    val l = LocalLayout.current
        Column(
            Modifier
                .fillMaxWidth(if (l.isPhone) 1f else 0.5f)
                .align(Alignment.BottomStart)
                .padding(bottom = 10.dp),
        ) {
            val d = details?.takeIf { it.item.id == item.id }
            val logo = Tmdb.img(d?.logoPath, "w500")
            // A fixed-size slot: the logo once it's known; the title as text only when there's no logo.
            Box(Modifier.height(if (l.isPhone) 48.dp else 60.dp).fillMaxWidth(), contentAlignment = Alignment.BottomStart) {
                if (logo != null) {
                    AsyncImage(
                        model = logo, contentDescription = item.title, contentScale = ContentScale.Fit,
                        alignment = Alignment.BottomStart,
                        modifier = Modifier.fillMaxHeight().widthIn(max = 280.dp).fillMaxWidth(),
                    )
                } else if (d != null) {
                    Text(item.title, color = VF.Text, fontSize = l.heroTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(8.dp))
            // An episode card: the ★ is the episode's own TMDb score (none, or not in yet: no ★). Never the
            // show's plot or score, even for the moment before the episode is in.
            val epCode = episodeOfCard(item)
            Text(metaLine(item, d, starRating = episode?.let { if (it.votes > 0) it.rating else 0.0 } ?: if (epCode != null) 0.0 else item.rating),
                color = VF.TextDim, fontSize = l.meta, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            // Always the same height (4 lines on TV), scrolling when there's more. An episode card: its
            // "S2 E4 · title" line, then its plot, in that same space.
            val lines = if (l.isPhone) 3 else 4
            if (episode != null || epCode != null) {
                val lineH = with(androidx.compose.ui.platform.LocalDensity.current) { (l.body * 1.35f).toDp() }
                Column(Modifier.height(lineH * lines + 2.dp)) {
                    Text(episode?.let { episodeHeadline(it) } ?: "S${epCode!!.first} E${epCode.second}", color = VF.Text, fontSize = l.body, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    AutoScrollText(
                        episode?.overview?.ifBlank { item.overview }.orEmpty(), color = VF.TextDim, fontSize = l.body, lineHeight = l.body * 1.35f,
                        maxLines = lines - 1, fixedHeight = true,
                    )
                }
            } else AutoScrollText(
                item.overview, color = VF.TextDim, fontSize = l.body, lineHeight = l.body * 1.35f,
                maxLines = lines, fixedHeight = true,
            )
        }
}

/**
 * Release date · rating · runtime or seasons · ★ score · genre. The date is the movie's release or the
 * show's first air date ("Dec 7, 2016"; the year alone when TMDb has no full date). Movie/TV Show isn't
 * spelled out (runtime or seasons already says which), and the score comes before the genres so a long
 * genre can't push it off.
 */
fun metaLine(item: MediaItem, d: Details?, genres: Int = 1, star: Boolean = true, starRating: Double = item.rating): String {
    val parts = mutableListOf<String>()
    val date = d?.item?.releaseDate?.ifBlank { null } ?: item.releaseDate
    val full = runCatching { java.time.LocalDate.parse(date.take(10)).format(java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy")) }.getOrNull()
    if (full != null) parts += full else if (item.year.isNotBlank()) parts += item.year
    if (d != null) {
        if (d.certification.isNotBlank()) parts += d.certification
        if (item.type == MediaType.MOVIE && d.runtime > 0) parts += "%dh %02dm".format(d.runtime / 60, d.runtime % 60)
        if (item.type == MediaType.TV && d.seasons.isNotEmpty()) {
            val n = d.seasons.count { it.number > 0 }
            parts += if (n == 1) "1 Season" else "$n Seasons"
        }
    }
    if (star && starRating > 0) parts += "★ %.1f".format(starRating)
    if (d != null) parts += mainGenres(d, genres)
    return parts.joinToString("  ·  ")
}

/**
 * TMDb's genres, main one first, with its long TV names shortened. "Animation" is skipped for anime
 * (the Anime tab already says so) when there's another genre to show.
 */
fun mainGenres(d: Details, count: Int): List<String> {
    val all = d.genres.map { GENRE_SHORT[it] ?: it }.distinct()
    val picked = if (d.isAnime && all.size > 1) all.filter { it != "Animation" } else all
    return picked.take(count)
}

private val GENRE_SHORT = mapOf(
    "Action & Adventure" to "Action",
    "Sci-Fi & Fantasy" to "Sci-Fi/Fantasy",
    "Science Fiction" to "Sci-Fi",
    "War & Politics" to "War",
)

/** Notes Home has already shown this run, so coming back to Home doesn't repeat them. */
object SignInNotes {
    @Volatile var traktTold = false
}

/** An episode card's line in the info panel: "S2 E4 · title", or just "S2 E4" when its name is only "Episode 4". */
internal fun episodeHeadline(ep: com.adamsbuilds.valflix.tmdb.Episode): String {
    val code = "S${ep.season} E${ep.number}"
    val name = ep.name.trim()
    val generic = name.isEmpty() || Regex("""(?i)^(episode|ep\.?)\s*0*${ep.number}$""").matches(name)
    return if (generic) code else "$code  ·  $name"
}

/**
 * A mouse wheel moves the rows a whole row per notch, gliding each one to the top like the remote does
 * (Android's own wheel scrolling moved a set distance and stopped half way through a row of posters).
 * Taken before the list's own wheel scrolling sees it; touch, the remote and dragging are untouched.
 */
private fun Modifier.wheelByRow(
    state: androidx.compose.foundation.lazy.LazyListState,
    count: Int,
    scope: kotlinx.coroutines.CoroutineScope,
): Modifier = this.then(Modifier.pointerInput(state, count) {
    var target = -1
    var job: kotlinx.coroutines.Job? = null
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
            if (e.type != androidx.compose.ui.input.pointer.PointerEventType.Scroll) continue
            val c = e.changes.firstOrNull() ?: continue
            val dy = c.scrollDelta.y
            if (dy == 0f || count == 0) continue
            c.consume()
            // Notches while still gliding count on from where it's heading, not where it is.
            val from = if (job?.isActive == true && target >= 0) target else state.firstVisibleItemIndex
            target = (from + if (dy > 0) 1 else -1).coerceIn(0, count - 1)
            val to = target
            job?.cancel()
            job = scope.launch { state.smoothScrollToItem(to) }
        }
    }
})
