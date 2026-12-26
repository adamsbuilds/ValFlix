package com.adamsbuilds.valflix.ui

import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned

import androidx.compose.foundation.border
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Shelf
import kotlinx.coroutines.delay

@Composable
fun SearchTab() {
    val graph = LocalContext.current.graph
    // Watched marks and "left" counts for the cards here: read the watch provider's lists if they're
    // missing or old (right after switching provider, these screens showed none until a title page was opened).
    LaunchedEffect(Unit) { graph.watch.refresh() }
    val nav = LocalNav.current
    val l = LocalLayout.current
    val focus = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    // The title you opened from the results: focus goes back to it.
    var lastOpened by rememberSaveable { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    // Lists under the titles: public Trakt, MDBList and WeTrakr lists matching the search…
    var publicLists by remember { mutableStateOf<List<Pair<String, List<com.adamsbuilds.valflix.accounts.TraktList>>>>(emptyList()) }
    LaunchedEffect(query) {
        if (query.trim().length < 3) { publicLists = emptyList(); return@LaunchedEffect }
        delay(600)
        val q = query.trim()
        publicLists = kotlinx.coroutines.coroutineScope {
            val trakt = async { runCatching { graph.trakt.searchLists(q) }.getOrDefault(emptyList()) }
            val mdb = async { if (graph.mdblist.linked) runCatching { graph.mdblist.searchLists(q) }.getOrDefault(emptyList()) else emptyList() }
            // WeTrakr's public lists: only for people who linked WeTrakr (they come out of ValFlix's shared allowance).
            val wt = async { if (graph.wetrakr.linked) runCatching { graph.wetrakr.searchLists(q) }.getOrDefault(emptyList()) else emptyList() }
            listOf("Trakt lists" to trakt.await(), "MDBList lists" to mdb.await(), "WeTrakr lists" to wt.await()).filter { it.second.isNotEmpty() }
        }
    }

    LaunchedEffect(query) {
        if (query.isBlank()) { results = emptyList(); return@LaunchedEffect }
        delay(450)
        searching = true
        // Titles with no artwork stay (something obscure may still be out there), after the ones with art.
        results = graph.tmdb.search(query).let { r ->
            val art = r.filter { it.posterPath != null || it.backdropPath != null }
            art + r.filter { it.posterPath == null && it.backdropPath == null }
        }
        searching = false
    }
    // Collections (box sets) named like the search, as their own row under the titles; focus goes back to the one opened.
    var lastCollection by rememberSaveable { mutableStateOf<Int?>(null) }
    var collections by remember { mutableStateOf<List<com.adamsbuilds.valflix.tmdb.CollectionHit>>(emptyList()) }
    LaunchedEffect(query) {
        if (query.trim().length < 2) { collections = emptyList(); return@LaunchedEffect }
        delay(450)
        collections = runCatching { graph.tmdb.searchCollections(query.trim()) }.getOrDefault(emptyList()).take(20)
    }
    // …and your own lists (on any linked service) named like the search or holding one of the top results.
    var yourLists by remember { mutableStateOf<List<com.adamsbuilds.valflix.accounts.TraktList>>(emptyList()) }
    LaunchedEffect(query, results) {
        if (query.trim().length < 3) { yourLists = emptyList(); return@LaunchedEffect }
        delay(700)
        yourLists = runCatching { matchingOwnLists(graph, query.trim(), results.take(3)) }.getOrDefault(emptyList())
    }
    val listGroups = (if (yourLists.isEmpty()) emptyList() else listOf("Your lists" to yourLists)) + publicLists

    Column(Modifier.fillMaxSize().background(VF.Bg).padding(top = l.barBottom + 10.dp)) {
        // On a TV the box doesn't grab the keyboard as soon as it's focused (that blocked moving
        // down to Recent searches): it's a button until OK is pressed, then it becomes the text field.
        var editing by remember { mutableStateOf(!l.isTv) }
        val fieldFocus = remember { FocusRequester() }
        val boxFocus = remember { FocusRequester() }
        var fieldHadFocus by remember { mutableStateOf(false) }
        var returnFocus by remember { mutableStateOf(false) }
        val boxModifier = Modifier.fillMaxWidth()
        // Voice search: the mic button, the remote's search key, or "search for … on ValFlix".
        val context = LocalContext.current
        var listening by remember { mutableStateOf(false) }
        var heard by remember { mutableStateOf("") }
        fun toast(msg: String) = android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
        val listener = remember {
            com.adamsbuilds.valflix.tv.VoiceListener(
                context,
                onPartial = { heard = it },
                onResult = { text -> listening = false; heard = ""; query = text; graph.prefs.addRecentSearch(text) },
                onFail = { nothing, _ ->
                    listening = false
                    heard = ""
                    toast(
                        if (nothing) "Didn't hear anything. If this keeps happening, your TV may not share its microphone with apps: use the mic on the keyboard instead."
                        else "Voice search couldn't start here. Use the mic on the keyboard instead (press OK on the search box)."
                    )
                },
            )
        }
        androidx.compose.runtime.DisposableEffect(Unit) { onDispose { listener.stop() } }
        androidx.activity.compose.BackHandler(enabled = listening) { listener.stop(); listening = false; heard = "" }
        // Older fallback: the system's own speech screen, for devices without an in-app recognizer.
        val systemVoice = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { res ->
            val text = res.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) { query = text; graph.prefs.addRecentSearch(text) }
        }
        val canSystemVoice = remember {
            runCatching {
                context.packageManager.queryIntentActivities(android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0).isNotEmpty()
            }.getOrDefault(false)
        }
        val canVoice = remember { listener.available || canSystemVoice }
        fun startListening() {
            heard = ""
            listening = true
            listener.start()
        }
        val micPermission = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startListening()
            else toast("ValFlix needs the microphone for voice search. You can still use the mic on the keyboard.")
        }
        val listen: () -> Unit = {
            when {
                listening -> { listener.stop(); listening = false; heard = "" }
                listener.available -> {
                    val granted = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (granted) startListening() else micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                }
                canSystemVoice -> {
                    val i = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Search movies and shows")
                    runCatching { systemVoice.launch(i) }.onFailure { toast("Voice search isn't available here. Use the mic on the keyboard instead.") }
                }
                else -> toast("Voice search isn't available here. Use the mic on the keyboard instead.")
            }
        }
        val launch = com.adamsbuilds.valflix.tv.Launch.request
        LaunchedEffect(launch) {
            val r = launch as? com.adamsbuilds.valflix.tv.LaunchRequest.Search ?: return@LaunchedEffect
            com.adamsbuilds.valflix.tv.Launch.request = null
            r.query?.takeIf { it.isNotBlank() }?.let { query = it; graph.prefs.addRecentSearch(it) }
            if (r.voice) listen()
        }
        // The search box and mic sit together in the middle of the screen.
        Row(Modifier.fillMaxWidth().padding(horizontal = l.edge), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.widthIn(max = 560.dp).weight(1f, fill = false)) {
                if (!editing) {
                    Focusable(
                        onClick = { fieldHadFocus = false; editing = true },
                        shape = RoundedCornerShape(50), scale = 1.02f, ring = false, focusRequester = boxFocus, modifier = boxModifier,
                    ) { focused ->
                        Row(
                            Modifier.fillMaxWidth().background(VF.Glass)
                                .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else VF.GlassBorder, RoundedCornerShape(50))
                                .padding(horizontal = 14.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Filled.Search, null, tint = VF.TextDim)
                            Spacer(Modifier.width(12.dp))
                            Text(
                                query.ifBlank { if (focused) "Press OK to type" else "Movies, shows, people…" },
                                color = if (query.isBlank()) VF.TextFaint else Color.White, fontSize = l.body, maxLines = 1,
                            )
                        }
                    }
                    if (returnFocus) LaunchedEffect(Unit) { delay(50); runCatching { boxFocus.requestFocus() }; returnFocus = false }
                } else {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        placeholder = { Text("Movies, shows, people…", color = VF.TextFaint) },
                        leadingIcon = { Icon(Icons.Filled.Search, null, tint = VF.TextDim) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {
                            graph.prefs.addRecentSearch(query)
                            if (l.isTv) { editing = false; returnFocus = true } else focus.moveFocus(FocusDirection.Down)
                        }),
                        shape = RoundedCornerShape(50),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                            focusedBorderColor = Color.White, unfocusedBorderColor = VF.GlassBorder,
                            focusedContainerColor = VF.Glass, unfocusedContainerColor = VF.Glass, cursorColor = Color.White,
                        ),
                        modifier = boxModifier.focusRequester(fieldFocus).onFocusChanged { f ->
                            if (f.isFocused) fieldHadFocus = true
                            // Moved off the box (Down to the results): back to the button form.
                            else if (l.isTv && fieldHadFocus) editing = false
                        },
                    )
                    if (l.isTv) LaunchedEffect(Unit) { delay(50); runCatching { fieldFocus.requestFocus() } }
                }
            }
            if (canVoice) {
                Spacer(Modifier.width(12.dp))
                Focusable(onClick = listen, shape = androidx.compose.foundation.shape.CircleShape, scale = 1.08f, ring = false) { focused ->
                    Box(
                        Modifier.size(54.dp).background(if (focused) Color.White else VF.Glass, androidx.compose.foundation.shape.CircleShape),
                        contentAlignment = Alignment.Center,
                    ) { MicIcon(if (focused) Color.Black else Color.White) }
                }
            }
        }
        if (listening) {
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp, start = l.edge, end = l.edge),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(10.dp).background(Color(0xFFFF453A), androidx.compose.foundation.shape.CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(if (heard.isBlank()) "Listening… say a movie or show" else "“$heard”", color = VF.Text, fontSize = l.body)
                Spacer(Modifier.width(10.dp))
                Text("(press the mic or Back to stop)", color = VF.TextFaint, fontSize = l.small)
            }
        }
        Spacer(Modifier.height(20.dp))
        Box(Modifier.fillMaxSize()) {
            when {
                searching && results.isEmpty() -> Loading(Modifier.align(Alignment.Center))
                query.isNotBlank() && results.isEmpty() && listGroups.isEmpty() && collections.isEmpty() -> Text("No results for “$query”", color = VF.TextDim, fontSize = l.body, modifier = Modifier.align(Alignment.Center))
                query.isBlank() -> RecentSearches(graph.prefs.recentSearches()) { query = it }
                // Titles first (that's what most searches are for), lists underneath.
                // Titles first (what most searches are for), then collections, then lists.
                else -> MediaGrid(results, footer = if (listGroups.isEmpty() && collections.isEmpty()) null else ({
                    Column {
                        if (collections.isNotEmpty()) Box(Modifier.padding(top = 18.dp).followInGrid()) {
                            CollectionTilesRow(
                                collections, restoreId = lastCollection,
                                // Opening a collection: the title grid mustn't take focus back to the last title.
                                onOpen = { lastCollection = it.id; lastOpened = "collection:${it.id}"; graph.prefs.addRecentSearch(query) },
                                onRestored = { lastCollection = null },
                            )
                        }
                        listGroups.forEach { (heading, group) ->
                            Box(Modifier.followInGrid()) {
                                TraktListRow(group, heading) { list ->
                                    graph.prefs.addRecentSearch(query)
                                    nav.push(Screen.Grid(listTitle(list), listPath(list)))
                                }
                            }
                        }
                    }
                }), restoreKey = lastOpened) { lastOpened = it.key(); graph.prefs.addRecentSearch(query); nav.open(it) }
            }
        }
    }
}

/** Your last searches, under the search box while it's empty; pick one to search it again. */
@Composable
private fun RecentSearches(recent: List<String>, onPick: (String) -> Unit) {
    val l = LocalLayout.current
    if (recent.isEmpty()) return
    androidx.compose.foundation.lazy.LazyColumn(
        contentPadding = PaddingValues(horizontal = l.edge, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.widthIn(max = 560.dp + l.edge * 2),
    ) {
        item {
            Text("Recent searches", color = VF.TextFaint, fontSize = l.small, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                modifier = Modifier.padding(start = 6.dp, bottom = 4.dp))
        }
        items(recent.size, key = { recent[it] }) { i ->
            Focusable(onClick = { onPick(recent[i]) }, shape = RoundedCornerShape(12.dp), scale = 1.02f, ring = false, modifier = Modifier.fillMaxWidth()) { focused ->
                Row(
                    Modifier.fillMaxWidth().background(if (focused) Color.White else VF.Glass).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(androidx.compose.material.icons.Icons.Filled.Search, null, tint = if (focused) Color.Black else VF.TextFaint, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(recent[i], color = if (focused) Color.Black else VF.Text, fontSize = l.body, maxLines = 1)
                }
            }
        }
    }
}

/**
 * Trakt lists as tiles (under the search results). Spans the full screen width with its own edge
 * margins, so the first and last tiles (and their focus outline) aren't cut off.
 */
@Composable
internal fun TraktListRow(lists: List<com.adamsbuilds.valflix.accounts.TraktList>, heading: String = "Trakt lists", onOpen: (com.adamsbuilds.valflix.accounts.TraktList) -> Unit) {
    val l = LocalLayout.current
    Column(Modifier.padding(top = 18.dp)) {
        Text(heading, color = VF.Text, fontSize = l.rowTitle, fontWeight = FontWeight.SemiBold)
        LazyRow(
            contentPadding = PaddingValues(horizontal = l.edge, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(l.gap),
            modifier = Modifier.layout { measurable, constraints ->
                // The grid around this row has side margins: widen the row past them, to the screen edges.
                val extra = l.edge.roundToPx() * 2
                val p = measurable.measure(constraints.copy(minWidth = constraints.maxWidth + extra, maxWidth = constraints.maxWidth + extra))
                layout(constraints.maxWidth, p.height) { p.place(-extra / 2, 0) }
            },
        ) {
            items(lists.distinctBy { it.service + ":" + it.user + "/" + it.id }, key = { it.service + ":" + it.user + "/" + it.id }) { list ->
                ListTile(list, { onOpen(list) }, onLongClick = { CardMenu.openList(list) })
            }
        }
    }
}

/** Titles as a wall of cards, in the card style and size picked in Settings (posters or landscape, Small or Large). */
/** Where focus is in a [MediaGrid] and the column Up/Down keep to (the one you last moved to sideways). */
private class GridKeys {
    var focused = -1
    var column = -1
    var vertical = false
    val requesters = HashMap<Int, FocusRequester>()
    /** The card Up/Down is heading for while its line is scrolled in (held keys keep counting from it). */
    var pending: Int? = null
    var job: kotlinx.coroutines.Job? = null
}

/**
 * Inside a [MediaGrid]'s footer (Search's collections and lists): scrolls the grid to show what's focused,
 * as the grid no longer follows focus on its own. Null outside a grid.
 */
private val LocalGridFollow = androidx.compose.runtime.staticCompositionLocalOf<((androidx.compose.ui.layout.LayoutCoordinates) -> Unit)?> { null }

/** Marks a row in a [MediaGrid]'s footer: when focus is in it, the grid scrolls to show it whole. */
@Composable
private fun Modifier.followInGrid(): Modifier {
    val follow = LocalGridFollow.current ?: return this
    val at = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(1) }
    return this.onGloballyPositioned { at[0] = it }.onFocusChanged { if (it.hasFocus) at[0]?.let(follow) }
}

/** For [MediaGrid], which scrolls itself to the focused card's line. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private val NoFollowFocus = object : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun MediaGrid(
    items: List<MediaItem>,
    header: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    state: androidx.compose.foundation.lazy.grid.LazyGridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState(),
    /** The card you opened last (its [key]): focus goes back to it when you come back. */
    restoreKey: String? = null,
    onClick: (MediaItem) -> Unit,
) {
    val l = LocalLayout.current
    val width = if (l.posters) l.posterWidth else l.cardWidth
    // Only once per visit: scrolling away and back later mustn't pull focus to it again.
    var pendingRestore by remember(restoreKey) { mutableStateOf(restoreKey) }
    // Worked out again on every change: lists and rows add cards to the same list as you scroll (a remembered
    // copy kept only the first batch, so the grid stopped at what had loaded).
    val shown = items.distinctBy { it.key() }
    val g = remember { GridKeys() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val marginPx = with(androidx.compose.ui.platform.LocalDensity.current) { 12.dp.toPx() }
    val headerCount = if (header != null) 1 else 0
    fun columns(): Int = state.layoutInfo.visibleItemsInfo.filter { it.key != "header" && it.key != "footer" }.maxOfOrNull { it.column + 1 } ?: 1
    fun onScreen(pos: Int) = state.layoutInfo.visibleItemsInfo.any { it.index == pos + headerCount }

    /**
     * The grid scrolls itself (Compose's follow-focus is off here): just enough to show the focused card's
     * whole line, measured from where the cards are laid out, not from a card mid-way through growing. That
     * grow animation made follow-focus nudge the grid a few pixels on every move along a line, which was
     * the bounce. Moving along a line that's already on screen now never scrolls at all.
     */
    suspend fun show(pos: Int) {
        val info = state.layoutInfo
        val card = info.visibleItemsInfo.firstOrNull { it.index == pos + headerCount }
        if (card == null) { state.scrollToItem(pos + headerCount); return }
        // The first line: back to the very top, so the title above the grid shows too.
        if (pos < columns()) {
            val first = info.visibleItemsInfo.firstOrNull { it.index == 0 }
            if (first != null) state.glideBy(first.offset.y.toFloat()) else state.animateScrollToItem(0)
            return
        }
        // Lines snap to one spot at the top: the line above is then wholly out of sight (a sliver of its
        // titles and progress bars showed before), and the focused card still has room to grow.
        val gap = info.mainAxisItemSpacing
        val lineTop = info.viewportStartOffset + gap - 1f
        val pitch = card.size.height + gap
        val grow = card.size.height * 0.06f
        val d = when {
            card.offset.y < lineTop - 1f -> card.offset.y - lineTop
            card.offset.y + card.size.height + grow > info.viewportEndOffset -> {
                // Down past the bottom: this line becomes the last whole one, the top still on the snap spot.
                val fit = ((info.viewportEndOffset - lineTop - grow + gap) / pitch).toInt().coerceAtLeast(1)
                card.offset.y - (fit - 1) * pitch - lineTop
            }
            else -> 0f
        }
        if (kotlin.math.abs(d) >= 1f) state.glideBy(d)
    }

    // The footer's own rows (sideways lists) still follow focus as usual; the grid follows it there too.
    val baseSpec = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
    val gridAt = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(1) }
    val follow: (androidx.compose.ui.layout.LayoutCoordinates) -> Unit = { part ->
        scope.launch {
            val grid = gridAt[0] ?: return@launch
            if (!grid.isAttached || !part.isAttached) return@launch
            val r = grid.localBoundingBoxOf(part, clipBounds = false)
            val h = grid.size.height
            val d = when {
                r.height + 2 * marginPx > h || r.top - marginPx < 0 -> r.top - marginPx
                r.bottom + marginPx > h -> r.bottom + marginPx - h
                else -> 0f
            }
            if (kotlin.math.abs(d) >= 1f) state.glideBy(d)
        }
    }

    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides NoFollowFocus) { LazyVerticalGrid(
        state = state,
        columns = GridCells.Adaptive(width),
        contentPadding = PaddingValues(start = l.edge, end = l.edge, bottom = l.safeV + 20.dp, top = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(l.gap),
        verticalArrangement = Arrangement.spacedBy(l.gap),
        // Up and Down go straight to the card in the same column, held down too. When the next line isn't on
        // screen yet (holding the key outruns the scrolling), it's scrolled in first and then focused, rather
        // than leaving it to Compose's focus search, which landed on whatever card was nearest.
        modifier = Modifier.fillMaxSize().onGloballyPositioned { gridAt[0] = it }.onPreviewKeyEvent { e ->
            if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val down = e.key == androidx.compose.ui.input.key.Key.DirectionDown
            val up = e.key == androidx.compose.ui.input.key.Key.DirectionUp
            if (!down && !up) { g.vertical = false; return@onPreviewKeyEvent false }
            g.vertical = true
            val at = g.pending ?: g.focused
            if (at !in shown.indices) return@onPreviewKeyEvent false
            val c = columns()
            val col = if (g.column in 0 until c) g.column else at % c
            val lineStart = at - at % c + if (down) c else -c
            if (lineStart < 0 || lineStart >= shown.size) return@onPreviewKeyEvent g.pending != null
            // The last line can be short: then its last card.
            val target = minOf(lineStart + col, shown.size - 1)
            val fr = g.requesters[target]
            if (g.pending == null && fr != null && onScreen(target)) return@onPreviewKeyEvent runCatching { fr.requestFocus() }.isSuccess
            g.pending = target
            if (g.job?.isActive != true) g.job = scope.launch {
                repeat(30) {
                    val t = g.pending ?: return@launch
                    if (onScreen(t)) {
                        g.requesters[t]?.let { r -> runCatching { r.requestFocus() } }
                        if (g.pending == t) { g.pending = null; return@launch }
                    } else {
                        val info = state.layoutInfo
                        val h = (info.visibleItemsInfo.firstOrNull { it.key != "header" && it.key != "footer" }?.size?.height ?: 300) + info.mainAxisItemSpacing
                        val below = t + headerCount > (info.visibleItemsInfo.lastOrNull()?.index ?: 0)
                        state.scrollBy(if (below) h.toFloat() else -h.toFloat())
                    }
                    androidx.compose.runtime.withFrameNanos { }
                }
                g.pending = null
            }
            true
        },
    ) {
        if (header != null) item(key = "header", span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) { header() }
        itemsIndexed(shown, key = { _, it -> it.key() }) { pos, item ->
            val fr = remember { FocusRequester() }
            androidx.compose.runtime.DisposableEffect(fr, pos) {
                g.requesters[pos] = fr
                onDispose { if (g.requesters[pos] === fr) g.requesters.remove(pos) }
            }
            val restore = pendingRestore != null && pendingRestore == item.key()
            if (restore) LaunchedEffect(Unit) {
                delay(80)
                if (runCatching { fr.requestFocus() }.isSuccess) pendingRestore = null
            }
            Box(Modifier.onFocusChanged { f ->
                // Focus left the cards (into the footer): Up/Down there are the footer's own.
                if (!f.hasFocus) { if (g.focused == pos) g.focused = -1; return@onFocusChanged }
                g.focused = pos
                val c = columns()
                if (!g.vertical || g.column !in 0 until c) g.column = pos % c
                // Landed in another column (some other way than Up/Down above): over to the one you were in.
                else if (pos % c != g.column) {
                    val target = pos - pos % c + g.column
                    if (target < shown.size) g.requesters[target]?.let { scope.launch { runCatching { it.requestFocus() } } }
                }
                scope.launch { show(pos) }
            }) {
                if (l.posters) PosterCard(item, width, { onClick(item) }, focusRequester = fr)
                else LandscapeCard(item, width, { onClick(item) }, focusRequester = fr)
            }
        }
        if (footer != null) item(key = "footer", span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides baseSpec,
                LocalGridFollow provides follow,
            ) { footer() }
        }
    } }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun LibraryTab() {
    val libContext = LocalContext.current
    val graph = libContext.graph
    val nav = LocalNav.current
    val l = LocalLayout.current
    var shelves by remember { mutableStateOf<List<Shelf>?>(null) }
    // The favorite collection opened last: focus goes back to its tile.
    var lastCollection by rememberSaveable { mutableStateOf<Int?>(null) }

    LaunchedEffect(Rows.version) {
        launch { graph.watch.refresh() }
        // Favorites, personal rows and your lists (as tiles), as picked in Settings › Appearance › Rows.
        Rows.awaitPlaybackUpdate()
        shelves = Rows.load(graph, Section.LIBRARY)
    }

    Box(Modifier.fillMaxSize().background(VF.Bg)) {
        val s = shelves
        when {
            s == null -> Loading(Modifier.align(Alignment.Center))
            s.isEmpty() -> Column(Modifier.align(Alignment.Center).padding(l.edge), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Your Library", color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Text(
                    "Things you start watching show up here, and so do your favorites (long-press a title, or use the heart on its page). " +
                        "Link Trakt, Simkl, MDBList, PunchPlay or WeTrakr in Settings › Accounts to bring in your watchlists and lists.",
                    color = VF.TextDim, fontSize = l.body,
                )
            }
            // Starts below the tab bar (not behind it), so pressing down on the tabs finds the rows.
            else -> {
            val rowSpec = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
            // Same scrolling as before, minus the small bounce from a card's grow animation.
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides steady(rowSpec)) {
            LazyColumn(Modifier.fillMaxSize().padding(top = l.barBottom + 6.dp), contentPadding = PaddingValues(bottom = l.screenH * 0.4f)) {
                items(s.distinctBy { it.title }, key = { it.title }) { shelf ->
                    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowSpec) {
                        val tiles = shelf.collections
                        if (tiles != null) Box(Modifier.padding(horizontal = l.edge)) {
                            CollectionTilesRow(tiles, heading = shelf.title, restoreId = lastCollection,
                                onOpen = { lastCollection = it.id }, onRestored = { lastCollection = null })
                        } else
                        ShelfRow(
                            shelf.title, shelf.items,
                            onClick = {
                                when {
                                    shelf.direct -> QuickPlay.start(libContext, nav, it)
                                    // A cloud row: a movie's copy plays straight away (an unmatched file already does), a show opens its page.
                                    shelf.cloud != null && it.id > 0 -> QuickPlay.start(libContext, nav, it, shelf.cloud)
                                    else -> nav.open(it)
                                }
                            },
                            posters = if (shelf.landscape && graph.prefs.progressRowsLandscape) false else null,
                            direct = shelf.direct,
                            cloud = shelf.cloud,
                            sortKey = shelf.sortKey,
                            lists = shelf.lists,
                            onListClick = { list -> nav.push(Screen.Grid(listTitle(list), listPath(list))) },
                            feed = shelf.feed,
                        )
                    }
                }
            }
            }
            }
        }
    }
}

@Composable
fun GridScreen(title: String, sourceId: String) {
    val graph = LocalContext.current.graph
    // Watched marks and "left" counts for the cards here: read the watch provider's lists if they're
    // missing or old (right after switching provider, these screens showed none until a title page was opened).
    LaunchedEffect(Unit) { graph.watch.refresh() }
    val nav = LocalNav.current
    val l = LocalLayout.current
    // Every title on the list; artwork is looked up in batches as you scroll, so long lists open fast.
    // Kept for a while after you open a title, so coming back finds the list as you left it.
    val data = remember(sourceId) { GridCache.get(sourceId) }
    var refs by data::refs
    val items = data.items
    var done by data::done
    var lastOpened by rememberSaveable(sourceId) { mutableStateOf<String?>(null) }
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    // A public WeTrakr list (from Search) loads 100 titles at a time.
    val wtPublic = sourceId.removePrefix("list:wetrakr:").takeIf { it != sourceId && it.startsWith(com.adamsbuilds.valflix.accounts.WeTrakr.PUBLIC) }
    // One of your own Trakt lists: its cards can be taken off it.
    var ownList by remember(sourceId) {
        mutableStateOf(
            if (!sourceId.startsWith("trakt:") || !graph.trakt.linked) null else {
                val (user, id) = sourceId.removePrefix("trakt:").split("/", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                graph.trakt.cachedMyLists().firstOrNull { it.user == user && it.id == id }
            }
        )
    }
    // One of your MDBList or PunchPlay lists (list:<service>:<id>): its cards can be taken off it too.
    LaunchedEffect(sourceId) {
        val parts = sourceId.split(":", limit = 3)
        if (parts.size == 3 && parts[0] == "list" && !parts[2].startsWith(com.adamsbuilds.valflix.accounts.WeTrakr.PUBLIC)) {
            val service = graph.listService(parts[1])?.takeIf { it.linked } ?: return@LaunchedEffect
            ownList = runCatching { service.myLists() }.getOrDefault(emptyList()).firstOrNull { it.id == parts[2] }
        }
    }
    var removedCount by data::removed
    LaunchedEffect(ListEvents.version) {
        val last = ListEvents.last
        val gone = ListEvents.removed
        val own = ownList
        if (own != null && gone != null && last?.id == own.id && last.user == own.user && last.service == own.service) {
            if (items.removeAll { it.type == gone.first && it.id == gone.second }) removedCount++
        }
    }
    LaunchedEffect(sourceId) {
        if (refs != null) return@LaunchedEffect
        refs = runCatching {
            when {
                sourceId.startsWith("mdblist:") -> graph.mdblist.listItems(sourceId.removePrefix("mdblist:"))
                // similar:<movie|tv>:<id> (More like this): TMDb's recommendations, then its similar titles.
                sourceId.startsWith("similar:") -> {
                    val parts = sourceId.split(":")
                    val type = if (parts.getOrNull(1) == "tv") MediaType.TV else MediaType.MOVIE
                    val id = parts.getOrNull(2)?.toIntOrNull() ?: 0
                    val recs = graph.tmdb.details(type, id)?.recommendations.orEmpty()
                    val similar = runCatching { graph.tmdb.similar(type, id) }.getOrDefault(emptyList())
                    (recs + similar).distinctBy { it.type to it.id }.map { it.type to it.id }
                }
                // list:<service>:<list id> (MDBList, PunchPlay)
                sourceId.startsWith("list:") -> {
                    val parts = sourceId.split(":", limit = 3)
                    graph.listService(parts.getOrElse(1) { "" })?.listItems("", parts.getOrElse(2) { "" }).orEmpty()
                }
                // trakt:<owner>/<list id>
                sourceId.startsWith("trakt:") -> {
                    val (user, id) = sourceId.removePrefix("trakt:").split("/", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                    graph.trakt.listItems(user, id)
                }
                else -> emptyList()
            }
        }.getOrDefault(emptyList())
    }
    LaunchedEffect(refs) {
        val all = refs ?: return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { (gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) to items.size }
            .collect { (last, have) ->
                if (done < all.size && last >= have - 24) {
                    val batch = all.subList(done, minOf(all.size, done + 60))
                    val got = runCatching { graph.tmdb.basics(batch) }.getOrDefault(emptyList())
                    done += batch.size
                    items.addAll(got)
                } else if (done >= all.size && last >= have - 24 && wtPublic != null && data.more) {
                    // A public WeTrakr list: its next 100 titles only when you scroll near the end.
                    val next = runCatching { graph.wetrakr.publicPage(wtPublic, data.page + 1) }.getOrNull()
                    if (next == null) data.more = false
                    else {
                        data.page++
                        data.more = next.second
                        val fresh = next.first.filter { it !in all }
                        if (fresh.isNotEmpty()) refs = all + fresh
                    }
                }
            }
    }
    Column(Modifier.fillMaxSize().background(VF.Bg).statusBarsPadding().padding(top = l.safeV)) {
        Row(Modifier.padding(start = l.edge, end = l.edge, bottom = 12.dp), verticalAlignment = Alignment.Bottom) {
            Text(title, color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
            refs?.takeIf { it.isNotEmpty() }?.let {
                Spacer(Modifier.width(14.dp))
                Text("${it.size - removedCount} titles", color = VF.TextFaint, fontSize = l.meta, modifier = Modifier.padding(bottom = 4.dp))
            }
        }
        val all = refs
        when {
            all == null || (items.isEmpty() && done < all.size) -> Box(Modifier.fillMaxSize()) { Loading(Modifier.align(Alignment.Center)) }
            items.isEmpty() -> Box(Modifier.fillMaxSize()) {
                Text("This list is empty or couldn't be loaded.", color = VF.TextDim, fontSize = l.body, modifier = Modifier.align(Alignment.Center))
            }
            else -> androidx.compose.runtime.CompositionLocalProvider(LocalCardContext provides CardContext(list = ownList)) {
                MediaGrid(items, state = gridState, restoreKey = lastOpened, footer = if (done < all.size) ({
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { Loading() }
                }) else null) { lastOpened = it.key(); nav.open(it) }
            }
        }
    }
}

/** A list grid's titles, kept for a while so coming back from a title doesn't reload it. */
internal class GridData {
    val at = System.currentTimeMillis()
    var refs by mutableStateOf<List<com.adamsbuilds.valflix.accounts.Ref>?>(null)
    val items = androidx.compose.runtime.mutableStateListOf<MediaItem>()
    var done by androidx.compose.runtime.mutableIntStateOf(0)
    var removed by androidx.compose.runtime.mutableIntStateOf(0)
    /** A list loaded a page at a time (public WeTrakr lists): the last page read, and whether there's another. */
    var page = 1
    var more = true
}

internal object GridCache {
    private val grids = LinkedHashMap<String, GridData>()

    @Synchronized fun get(sourceId: String): GridData {
        grids[sourceId]?.takeIf { System.currentTimeMillis() - it.at < 30 * 60_000L }?.let { return it }
        // A few lists at most: long ones hold hundreds of titles.
        while (grids.size >= 4) grids.remove(grids.keys.first())
        return GridData().also { grids[sourceId] = it }
    }

    @Synchronized fun drop(sourceId: String) { grids.remove(sourceId) }
}

/** A small microphone, drawn (the app only bundles the core icon set). */
@Composable
private fun MicIcon(color: Color) {
    androidx.compose.foundation.Canvas(Modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        drawRoundRect(color, androidx.compose.ui.geometry.Offset(w * 0.35f, h * 0.05f), androidx.compose.ui.geometry.Size(w * 0.3f, h * 0.55f), androidx.compose.ui.geometry.CornerRadius(w * 0.15f))
        drawArc(color, 0f, 180f, false, androidx.compose.ui.geometry.Offset(w * 0.2f, h * 0.2f), androidx.compose.ui.geometry.Size(w * 0.6f, h * 0.55f), style = androidx.compose.ui.graphics.drawscope.Stroke(w * 0.08f))
        drawLine(color, androidx.compose.ui.geometry.Offset(w * 0.5f, h * 0.75f), androidx.compose.ui.geometry.Offset(w * 0.5f, h * 0.92f), w * 0.08f)
        drawLine(color, androidx.compose.ui.geometry.Offset(w * 0.32f, h * 0.93f), androidx.compose.ui.geometry.Offset(w * 0.68f, h * 0.93f), w * 0.08f)
    }
}

/**
 * Your own lists, on every linked service, that are named like [query] or already hold one of [top]
 * (the first few search results). Each list's contents are read once a session.
 */
private suspend fun matchingOwnLists(graph: com.adamsbuilds.valflix.AppGraph, query: String, top: List<MediaItem>): List<com.adamsbuilds.valflix.accounts.TraktList> =
    kotlinx.coroutines.coroutineScope {
        val q = query.lowercase()
        val refs = top.map { it.type to it.id }.toSet()
        graph.listServices().flatMap { svc ->
            runCatching { svc.myLists() }.getOrDefault(emptyList()).take(25).map { lst ->
                async {
                    val named = q in lst.name.lowercase()
                    val holds = !named && refs.isNotEmpty() && runCatching { ListMembership.of(svc, lst).any { it in refs } }.getOrDefault(false)
                    if (named || holds) lst else null
                }
            }
        }.mapNotNull { it.await() }
    }

/**
 * Expand this row: the row's cards as an icon wall (4 or more across, scrolled down a row at a time),
 * loading more as you near the end when the row keeps going. Picking a card does what it does in the row.
 */
@Composable
fun RowGridScreen(rowKey: String) {
    val nav = LocalNav.current
    val l = LocalLayout.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val row = ExpandedRows.get(rowKey)
    if (row == null) { LaunchedEffect(Unit) { nav.back() }; return }
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    var lastOpened by rememberSaveable(rowKey) { mutableStateOf<String?>(null) }
    val feed = row.feed
    val items = feed?.items ?: row.items()
    // An endless row loads its next batch as you near the bottom.
    if (feed != null) LaunchedEffect(feed) {
        androidx.compose.runtime.snapshotFlow { (gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) to feed.items.size }
            .collect { (last, have) -> if (last >= have - 12) feed.loadMore() }
    }
    Column(Modifier.fillMaxSize().background(VF.Bg).statusBarsPadding().padding(top = l.safeV)) {
        Row(Modifier.padding(start = l.edge, end = l.edge, bottom = 12.dp), verticalAlignment = Alignment.Bottom) {
            Text(row.title, color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(14.dp))
            Text("${items.size}${if (feed != null && !feed.ended) "+" else ""} titles", color = VF.TextFaint, fontSize = l.meta, modifier = Modifier.padding(bottom = 4.dp))
        }
        androidx.compose.runtime.CompositionLocalProvider(LocalCardContext provides CardContext(direct = row.direct, cloud = row.cloud)) {
            MediaGrid(items, state = gridState, restoreKey = lastOpened, footer = if (feed != null && feed.loading) ({
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { Loading() }
            }) else null) {
                lastOpened = it.key()
                when {
                    row.direct -> QuickPlay.start(context, nav, it)
                    row.cloud != null && it.id > 0 -> QuickPlay.start(context, nav, it, row.cloud)
                    else -> nav.open(it)
                }
            }
        }
    }
}
