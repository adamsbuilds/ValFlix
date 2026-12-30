package com.adamsbuilds.valflix.ui

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import kotlinx.coroutines.launch
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.adamsbuilds.valflix.accounts.WatchMark
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.ui.platform.LocalContext
import com.adamsbuilds.valflix.tmdb.Tmdb
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay

fun MediaItem.key(): String = "${type.path}:$id"

/**
 * One scroll feel for every up/down list: a short ease-out glide (~250ms) instead of the default
 * spring, quicker while a direction key is held so fast scrolling never lags behind.
 */
object SmoothScroll {
    /** A D-pad key is auto-repeating (held down). Set by MainActivity. */
    @Volatile var repeating = false
    /**
     * A critically damped spring (no bounce). Unlike a fixed-length tween it carries its speed when the
     * target changes mid-move (the next key press, a list following focus frame by frame): a tween
     * started over from a standstill each time, which showed as a crawl in Library and stop-start
     * jerks on show pages. Held keys use a stiffer spring so fast scrolling keeps up.
     */
    val spec: androidx.compose.animation.core.AnimationSpec<Float>
        get() = androidx.compose.animation.core.spring(dampingRatio = 1f, stiffness = if (repeating) 1500f else 380f, visibilityThreshold = 0.5f)
}

/** One glide per list, so a new move picks up the current one's speed instead of starting from rest. */
private class Glide { val anim = androidx.compose.animation.core.Animatable(0f) }
private val glides = java.util.WeakHashMap<androidx.compose.foundation.gestures.ScrollableState, Glide>()

/**
 * Scrolls [distance] with [SmoothScroll]'s spring. Asked again while still moving (another key press),
 * it heads for the new spot at the speed it already has: one continuous movement, no stop and restart.
 */
suspend fun androidx.compose.foundation.gestures.ScrollableState.glideBy(distance: Float) {
    if (kotlin.math.abs(distance) < 1f) return
    val g = synchronized(glides) { glides.getOrPut(this) { Glide() } }
    if (!g.anim.isRunning && kotlin.math.abs(g.anim.value) > 100_000f) g.anim.snapTo(0f)
    val target = g.anim.value + distance
    scroll {
        var last = g.anim.value
        g.anim.animateTo(target, SmoothScroll.spec) {
            scrollBy(value - last)
            last = value
        }
    }
}

/** [base]'s idea of how far to scroll, with [SmoothScroll]'s glide. */
@OptIn(ExperimentalFoundationApi::class)
fun smooth(base: BringIntoViewSpec): BringIntoViewSpec = object : BringIntoViewSpec {
    @Suppress("OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec: androidx.compose.animation.core.AnimationSpec<Float> get() = SmoothScroll.spec
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        base.calculateScrollDistance(offset, size, containerSize)
}

/** Lists inside get [SmoothScroll]'s glide when they follow focus up and down. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SmoothVertical(content: @Composable () -> Unit) {
    val base = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
    val spec = remember(base) { smooth(base) }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides spec, content = content)
}

/**
 * [SmoothVertical] for grids of cards: moving left and right along a line of cards asks the grid to
 * show each newly focused card, mid-way through its grow animation, and those few-pixel nudges made
 * the whole grid bounce. They're ignored ([steady]); moving up or down a line is always a bigger move.
 * While [state] is still gliding to a new line they're not ignored: stopping the glide dead there
 * made it overshoot and come back, the bounce on the first move along each new line.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SteadyVertical(state: androidx.compose.foundation.gestures.ScrollableState, content: @Composable () -> Unit) {
    val base = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
    val spec = remember(base, state) { steady(base) { state.isScrollInProgress } }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides spec, content = content)
}

/**
 * Glides item [index] to the top of the list (where [androidx.compose.foundation.lazy.LazyListState.animateScrollToItem]
 * would put it) with [SmoothScroll]'s feel. Far-off items still jump there directly.
 */
suspend fun androidx.compose.foundation.lazy.LazyListState.smoothScrollToItem(index: Int) {
    val info = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    if (info == null) { animateScrollToItem(index); return }
    val distance = info.offset.toFloat()
    if (kotlin.math.abs(distance) < 1f) return
    glideBy(distance)
}

/**
 * Scrolls the focused card to a fixed spot near the top of the list, leaving [leadPx] above it
 * for the row's title, so rows don't drift as you move up and down.
 */
@OptIn(ExperimentalFoundationApi::class)
fun pinToTop(leadPx: Float): BringIntoViewSpec = object : BringIntoViewSpec {
    @Suppress("OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec: androidx.compose.animation.core.AnimationSpec<Float> get() = SmoothScroll.spec
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val distance = offset - leadPx
        // Moving along a row asks again with the newly focused card, which is mid-way through its
        // grow animation, so its top edge is a few pixels off. Ignoring those small nudges stops
        // the rows bouncing; changing rows is always a much bigger move.
        return if (kotlin.math.abs(distance) < size * 0.15f) 0f else distance
    }
}

/**
 * Wraps a scroll spec so the small nudges caused by a card's grow animation are ignored:
 * moving along a row then never makes the page bounce up and down. When [moving] says a scroll is
 * still under way, the real distance is kept, so the glide finishes instead of being stopped short.
 */
@OptIn(ExperimentalFoundationApi::class)
fun steady(base: BringIntoViewSpec, moving: () -> Boolean = { false }): BringIntoViewSpec = object : BringIntoViewSpec {
    @Suppress("OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec: androidx.compose.animation.core.AnimationSpec<Float> get() = SmoothScroll.spec
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val d = base.calculateScrollDistance(offset, size, containerSize)
        return if (kotlin.math.abs(d) < size * 0.15f && !moving()) 0f else d
    }
}

/**
 * The one focus treatment used everywhere: lift (scale), shadow and a crisp white outline
 * so the selected item is obvious from across the room. Works for D-pad focus and touch.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun Focusable(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(10.dp),
    scale: Float = 1.1f,
    onFocus: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    ring: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
    /** Holding OK (or the Menu button, or a long press on touch). */
    onLongClick: (() -> Unit)? = null,
    content: @Composable BoxScope.(focused: Boolean) -> Unit,
) {
    val interaction = interactionSource ?: remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val animatedScale by animateFloatAsState(if (focused) scale else 1f, tween(150), label = "focusScale")
    val currentOnFocus by rememberUpdatedState(onFocus)
    val currentClick by rememberUpdatedState(onClick)
    val currentLong by rememberUpdatedState(onLongClick)
    LaunchedEffect(focused) { if (focused) currentOnFocus?.invoke() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var holdJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var longFired by remember { mutableStateOf(false) }
    Box(
        modifier
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .then(
                if (onLongClick == null) Modifier else Modifier.onPreviewKeyEvent { e ->
                    // Remote: a quick press of OK clicks; holding it for half a second opens the menu instead.
                    when (e.key) {
                        Key.Menu -> { if (e.type == KeyEventType.KeyUp) currentLong?.invoke(); true }
                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                            when {
                                e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0 -> {
                                    longFired = false
                                    holdJob?.cancel()
                                    holdJob = scope.launch {
                                        delay(500)
                                        longFired = true
                                        // The menu opens while OK is still held: its release mustn't press the menu's first button.
                                        LongPressGuard.arm()
                                        currentLong?.invoke()
                                    }
                                }
                                e.type == KeyEventType.KeyUp -> {
                                    holdJob?.cancel()
                                    if (!longFired) currentClick()
                                    longFired = false
                                }
                            }
                            true
                        }
                        else -> false
                    }
                }
            )
            .graphicsLayer { scaleX = animatedScale; scaleY = animatedScale }
            .shadow(if (focused && ring) 18.dp else 0.dp, shape, clip = false)
            .clip(shape)
            .then(
                if (onLongClick == null) Modifier.clickable(interactionSource = interaction, indication = null, onClick = onClick)
                else Modifier.combinedClickable(interactionSource = interaction, indication = null, onClick = onClick, onLongClick = onLongClick)
            ),
    ) {
        content(focused)
        if (focused && ring) {
            Box(Modifier.matchParentSize().border(3.dp, Color.White, shape))
        }
    }
}

/**
 * After a hold-OK opens a menu, the menu (a separate window) gets the OK release and any
 * auto-repeats of the press still in progress. This swallows those so nothing in it is pressed.
 */
object LongPressGuard {
    @Volatile private var armedAt = 0L
    fun arm() { armedAt = System.currentTimeMillis() }

    /** True when [e] is the tail of the held OK press and should be ignored. */
    fun swallow(e: androidx.compose.ui.input.key.KeyEvent): Boolean {
        if (armedAt == 0L) return false
        if (System.currentTimeMillis() - armedAt > 10_000) { armedAt = 0L; return false }
        if (e.key != Key.DirectionCenter && e.key != Key.Enter && e.key != Key.NumPadEnter) return false
        return when {
            e.type == KeyEventType.KeyUp -> { armedAt = 0L; true }
            e.nativeKeyEvent.repeatCount > 0 -> true
            else -> { armedAt = 0L; false } // a fresh press
        }
    }
}

/** Asks for focus once, a moment after it's composed (when the target exists). */
@Composable
fun RequestFocusOnce(requester: FocusRequester, key: Any? = Unit) {
    LaunchedEffect(key) {
        delay(80)
        runCatching { requester.requestFocus() }
    }
}

/** Puts focus back on a card you came back to, then reports it done so it happens only once. */
@Composable
private fun RestoreFocus(requester: FocusRequester, what: String, landed: () -> Boolean, done: () -> Unit) {
    LaunchedEffect(Unit) {
        // Let the page settle (rows in, the row scrolled back) first, then make sure focus really
        // landed: a request made while the page is still moving can be lost, so it's tried again.
        delay(120)
        var tries = 0
        while (tries < 8) {
            tries++
            runCatching { requester.requestFocus() }
            delay(120)
            if (landed()) break
        }
        val ok = landed()
        com.adamsbuilds.valflix.core.AppLog.i("nav", if (ok) "back: focus on $what (try $tries)" else "back: couldn't focus $what after $tries tries")
        done()
    }
}

/** Progress bar when started (a rewatch too); otherwise a check mark when watched. Drawn over card artwork. */
@Composable
fun BoxScope.WatchOverlay(mark: WatchMark?) {
    if (mark == null) return
    val l = LocalLayout.current
    val inProgress = mark.progress != null && mark.progress > 0f && mark.progress < 0.92f
    if (mark.watched && !inProgress) {
        Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.25f)))
        Box(
            Modifier.align(Alignment.TopEnd).padding(6.dp).size(if (l.isPhone) 22.dp else 24.dp)
                .clip(CircleShape).background(Color.White),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Check, contentDescription = "Watched", tint = Color.Black, modifier = Modifier.size(16.dp))
        }
    } else if (mark.progress != null && mark.progress > 0f) {
        val p = mark.progress.coerceIn(0f, 1f)
        Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(8.dp).height(4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.3f))) {
            Box(Modifier.fillMaxWidth(p).height(4.dp).background(Color.White))
        }
    }
}

/** "5 left" in the top-right corner of a show you've started and not finished (aired episodes only). */
@Composable
fun BoxScope.EpisodesLeft(item: MediaItem) {
    if (item.type != MediaType.TV) return
    val graph = LocalContext.current.graph
    if (!graph.watch.hasWatchedEpisodes(item.id)) return
    LaunchedEffect(item.id) { graph.watch.ensureAired(item.id) }
    val left = graph.watch.episodesLeft(item.id) ?: return
    val l = LocalLayout.current
    Text(
        "$left left",
        color = Color.White, fontSize = l.small, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
            .clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.65f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** A small heart in the top-left corner of a card you've favorited. */
@Composable
fun BoxScope.FavoriteMark(item: MediaItem) {
    val graph = LocalContext.current.graph
    if (!graph.favorites.has(item.type, item.id)) return
    Box(
        Modifier.align(Alignment.TopStart).padding(6.dp).size(24.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.65f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Filled.Favorite, contentDescription = "Favorite", tint = Color(0xFFFF4D6D), modifier = Modifier.size(15.dp))
    }
}

/** Material's cloud, for things in your debrid cloud (the core icon set doesn't have it). */
val CloudIcon: androidx.compose.ui.graphics.vector.ImageVector by lazy {
    androidx.compose.ui.graphics.vector.ImageVector.Builder("Cloud", 24.dp, 24.dp, 24f, 24f).addPath(
        pathData = androidx.compose.ui.graphics.vector.PathParser()
            .parsePathString("M19.35,10.04C18.67,6.59 15.64,4 12,4 9.11,4 6.6,5.64 5.35,8.04 2.34,8.36 0,10.91 0,14c0,3.31 2.69,6 6,6h13c2.76,0 5,-2.24 5,-5 0,-2.64 -2.05,-4.78 -4.65,-4.96z")
            .toNodes(),
        fill = androidx.compose.ui.graphics.SolidColor(Color.White),
    ).build()
}

/** A small cloud in the top-left corner (after the heart) of anything in your debrid cloud. */
@Composable
fun BoxScope.CloudBadge(show: Boolean, afterHeart: Boolean = false) {
    if (!show) return
    Box(
        Modifier.align(Alignment.TopStart).padding(start = if (afterHeart) 34.dp else 6.dp, top = 6.dp).size(24.dp)
            .clip(CircleShape).background(Color.Black.copy(alpha = 0.65f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(CloudIcon, contentDescription = "In your debrid cloud", tint = Color(0xFF7FD3FF), modifier = Modifier.size(15.dp))
    }
}

/** Each kind of server's color, for its marks and badges. */
fun serverColor(kind: com.adamsbuilds.valflix.servers.ServerKind): Color = when (kind) {
    com.adamsbuilds.valflix.servers.ServerKind.PLEX -> Color(0xFFEBAF00)
    com.adamsbuilds.valflix.servers.ServerKind.JELLYFIN -> Color(0xFFBB7FE0)
    com.adamsbuilds.valflix.servers.ServerKind.EMBY -> Color(0xFF6CCB65)
}

private val serverIcons = java.util.concurrent.ConcurrentHashMap<List<com.adamsbuilds.valflix.servers.ServerKind>, androidx.compose.ui.graphics.vector.ImageVector>()

/**
 * A media server: units one above the other, drawn for ValFlix. One for each kind of server that has the title, in its
 * color; two of the same color for just one.
 */
internal fun serverIcon(kinds: List<com.adamsbuilds.valflix.servers.ServerKind>) = serverIcons.getOrPut(kinds) {
    val units = if (kinds.size == 1) kinds + kinds else kinds
    // Two units of 8 with 2 between, or three of 6 with 1.5 between.
    val h = if (units.size == 2) 8f else 6f
    val step = if (units.size == 2) 10f else 7.5f
    val top = if (units.size == 2) 3f else 1.5f
    val r = if (units.size == 2) 2f else 1.6f
    val builder = androidx.compose.ui.graphics.vector.ImageVector.Builder("Server", 24.dp, 24.dp, 24f, 24f)
    units.forEachIndexed { i, kind ->
        val y = top + i * step
        val side = h - 2 * r
        builder.addPath(
            pathData = androidx.compose.ui.graphics.vector.PathParser().parsePathString(
                "M${2 + r},${y}H${22 - r}a$r,$r 0,0 1,$r ${r}v${side}a$r,$r 0,0 1,-$r ${r}H${2 + r}a$r,$r 0,0 1,-$r -${r}v-${side}a$r,$r 0,0 1,$r -${r}z" +
                    "M5,${y + h / 2 - 1}v2h2v-2z",
            ).toNodes(),
            pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
            fill = androidx.compose.ui.graphics.SolidColor(serverColor(kind)),
        )
    }
    builder.build()
}

/** A small server in the top-left corner of anything on your own servers, after the heart and the cloud ([place] of them). */
@Composable
fun BoxScope.ServerBadge(kinds: List<com.adamsbuilds.valflix.servers.ServerKind>, place: Int = 0) {
    if (kinds.isEmpty()) return
    ServerDot(kinds, Modifier.align(Alignment.TopStart).padding(start = (6 + 28 * place).dp, top = 6.dp))
}

/** The server badge itself, also shown beside each server in Settings (so it's clear there what it means on a card). */
@Composable
fun ServerDot(kinds: List<com.adamsbuilds.valflix.servers.ServerKind>, modifier: Modifier = Modifier) {
    Box(modifier.size(24.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.65f)), contentAlignment = Alignment.Center) {
        Icon(serverIcon(kinds), contentDescription = "On " + kinds.joinToString(" and ") { it.label }, tint = Color.Unspecified, modifier = Modifier.size(if (kinds.size > 2) 16.dp else 14.dp))
    }
}

/** The server mark on a card: a movie or show on one of your servers. */
@Composable
fun BoxScope.ServerMark(item: MediaItem) {
    val graph = LocalContext.current.graph
    @Suppress("UNUSED_VARIABLE") val changed = graph.servers.version
    val kinds = graph.servers.kindsOn(item)
    if (kinds.isEmpty()) return
    val cloud = graph.sources.cloud
    val ep = episodeOfCard(item)
    val inCloud = graph.prefs.cloudScrape && cloud.version >= 0 && if (ep != null) cloud.hasEpisode(item.id, ep.first, ep.second) else cloud.has(item)
    ServerBadge(kinds, place = (if (graph.favorites.has(item.type, item.id)) 1 else 0) + (if (inCloud) 1 else 0))
}

/** The cloud mark on a card: a movie or show in your debrid cloud, an episode card's own episode. */
@Composable
fun BoxScope.CloudMark(item: MediaItem) {
    val graph = LocalContext.current.graph
    val cloud = graph.sources.cloud
    @Suppress("UNUSED_VARIABLE") val changed = cloud.version
    if (!graph.prefs.cloudScrape) return
    val ep = episodeOfCard(item)
    val has = item.id < 0 || (if (ep != null) cloud.hasEpisode(item.id, ep.first, ep.second) else cloud.has(item))
    CloudBadge(has, afterHeart = graph.favorites.has(item.type, item.id))
    // In a cloud row: more than one copy of it there (Remove asks which). Above the progress bar.
    val copies = LocalCardContext.current.cloud?.takeIf { item.id > 0 }?.let { cloud.copies(it, item).size } ?: 0
    if (copies > 1) Text(
        "$copies copies",
        color = Color.White, fontSize = LocalLayout.current.small, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 16.dp)
            .clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.65f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** Watched state for a card: a movie's, or a show's check mark once every aired episode is watched. */
@Composable
fun watchMarkFor(item: MediaItem): WatchMark? {
    val graph = LocalContext.current.graph
    if (item.type == MediaType.MOVIE) return graph.watch.movie(item.id)
    // A card about one episode (Continue Watching, Next Episode) keeps its own progress instead.
    if (item.subtitle.isNotBlank()) return null
    val started = graph.watch.hasWatchedEpisodes(item.id)
    LaunchedEffect(item.id, started) { if (started) graph.watch.ensureAired(item.id) }
    return graph.watch.show(item.id)
}

@Composable
private fun CardTitle(text: String, focused: Boolean, subtitle: String = "") {
    val l = LocalLayout.current
    Text(
        text,
        color = if (focused) Color.White else VF.TextFaint,
        fontSize = l.cardTitle,
        fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 8.dp, start = 2.dp, end = 2.dp),
    )
    if (subtitle.isNotBlank()) Text(
        subtitle,
        color = if (focused) VF.TextDim else VF.TextFaint,
        fontSize = l.small,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 2.dp, end = 2.dp),
    )
}

@Composable
fun LandscapeCard(
    item: MediaItem,
    width: Dp,
    onClick: () -> Unit,
    onFocus: () -> Unit = {},
    focusRequester: FocusRequester? = null,
    progress: Float? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val cardContext = LocalCardContext.current
    Column(Modifier.width(width)) {
        Focusable(
            onClick = onClick, onFocus = onFocus, focusRequester = focusRequester, interactionSource = interaction,
            onLongClick = { CardMenu.open(item, context = cardContext) },
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
        ) { _ ->
            Box(Modifier.fillMaxSize().background(VF.Card)) {
                // An episode card shows that episode's picture; the show's own artwork when it has none.
                val url = Tmdb.img(item.stillPath ?: item.backdropPath, "w500") ?: Tmdb.img(item.posterPath, "w342")
                if (url != null) {
                    AsyncImage(model = url, contentDescription = item.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Text(item.title, color = VF.TextDim, fontSize = LocalLayout.current.small, modifier = Modifier.align(Alignment.Center).padding(8.dp), textAlign = TextAlign.Center)
                }
                val p = progress ?: item.progress
                WatchOverlay(if (p != null && p > 0f) WatchMark(false, p) else if (item.subtitle.isNotBlank()) null else watchMarkFor(item))
                FavoriteMark(item)
                CloudMark(item)
                ServerMark(item)
                EpisodesLeft(item)
            }
        }
        CardTitle(item.title, focused, item.subtitle)
    }
}

@Composable
fun PosterCard(item: MediaItem, width: Dp, onClick: () -> Unit, onFocus: () -> Unit = {}, focusRequester: FocusRequester? = null) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val cardContext = LocalCardContext.current
    Column(Modifier.width(width)) {
        Focusable(
            onClick = onClick, onFocus = onFocus, focusRequester = focusRequester, interactionSource = interaction,
            onLongClick = { CardMenu.open(item, context = cardContext) },
            modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f),
        ) { _ ->
            Box(Modifier.fillMaxSize().background(VF.Card)) {
                val url = Tmdb.img(item.posterPath, "w342")
                if (url != null) AsyncImage(url, item.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else Text(item.title, color = VF.TextDim, fontSize = LocalLayout.current.small, modifier = Modifier.align(Alignment.Center).padding(8.dp), textAlign = TextAlign.Center)
                val p = item.progress
                WatchOverlay(if (p != null && p > 0f) WatchMark(false, p) else if (item.subtitle.isNotBlank()) null else watchMarkFor(item))
                FavoriteMark(item)
                CloudMark(item)
                ServerMark(item)
                EpisodesLeft(item)
            }
        }
        if (LocalLayout.current.posterTitles) CardTitle(item.title, focused, item.subtitle)
    }
}

/**
 * A titled horizontal shelf of cards (landscape or posters, per Settings › Appearance).
 * Moving into a row always lands on its first card, and a row snaps back to the start
 * once focus leaves it, so going up and down never jumps to an old position.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ShelfRow(
    title: String,
    items: List<MediaItem>,
    onClick: (MediaItem) -> Unit,
    onFocus: (MediaItem) -> Unit = {},
    restoreKey: String? = null,
    firstFocus: FocusRequester? = null,
    posters: Boolean? = null,
    progressOf: (MediaItem) -> Float? = { null },
    /** Told when the first card comes and goes, so the page knows when it's safe to focus it. */
    onFirstCardAttached: (Boolean) -> Unit = {},
    /** Up/Down pressed inside the row (true = Up); return true when handled. */
    onVerticalKey: ((up: Boolean) -> Boolean)? = null,
    /** A row of Trakt list tiles instead of titles. */
    lists: List<com.adamsbuilds.valflix.accounts.TraktList>? = null,
    onListClick: (com.adamsbuilds.valflix.accounts.TraktList) -> Unit = {},
    /** Cards go straight to sources (Continue Watching and friends): their menu adds "Go to show/movie". */
    direct: Boolean = false,
    /** A debrid cloud row (the debrid's id): its cards' menu offers Remove from cloud. */
    cloud: String? = null,
    /** Focus went back to the [restoreKey] card: told once, so it never pulls focus back again later. */
    onRestored: () -> Unit = {},
    /** More cards to load as the row nears its end (endless rows). */
    feed: RowFeed? = null,
    /** The row's id when it can be sorted (its cards' menu offers Sort By). */
    sortKey: String? = null,
    /**
     * Coming back to this row: where the picked card was (its place in the row) and the row's first card
     * on screen then. If [restoreKey]'s title has left the row, the card now in that place takes focus.
     */
    restoreIndex: Int = -1,
    restoreFirstVisible: Int = -1,
    /** A card was picked: its place in the row and the row's first card on screen, for coming back. */
    onPicked: (index: Int, firstVisible: Int) -> Unit = { _, _ -> },
) {
    val l = LocalLayout.current
    val usePosters = posters ?: l.posters
    val rowState = rememberLazyListState()
    val cards: List<MediaItem> = feed?.items ?: items
    // The card focus goes back to: the same title, or (in the row you came from) the one now in its place.
    val shownCards = cards.distinctBy { it.key() }
    val restoreTo: String? = when {
        restoreKey == null -> null
        lists != null -> restoreKey
        shownCards.any { it.key() == restoreKey } -> restoreKey
        restoreIndex >= 0 && shownCards.isNotEmpty() -> shownCards[restoreIndex.coerceAtMost(shownCards.lastIndex)].key()
        else -> null
    }
    // Scroll the row back to where it was, so that card is built and can take focus.
    LaunchedEffect(restoreTo) {
        if (restoreTo == null || lists != null) return@LaunchedEffect
        val at = shownCards.indexOfFirst { it.key() == restoreTo }
        if (restoreIndex >= 0) com.adamsbuilds.valflix.core.AppLog.i(
            "nav",
            if (restoreTo == restoreKey) "back: \"$title\" card ${at + 1} of ${shownCards.size} (was ${restoreIndex + 1})"
            else "back: $restoreKey isn't in \"$title\" now (${shownCards.size} cards): using card ${at + 1}",
        )
        if (at > 0) rowState.scrollToItem(if (restoreFirstVisible in 0..at) restoreFirstVisible else at)
    }
    if (feed != null) {
        // Six cards from the end, the next batch starts loading; it carries on as long as you scroll.
        LaunchedEffect(feed) {
            androidx.compose.runtime.snapshotFlow {
                (rowState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) to feed.items.size
            }.collect { (last, size) ->
                if (!feed.ended && !feed.loading && size > 0 && last >= size - 6) feed.loadMore()
            }
        }
    }
    val firstCard = firstFocus ?: remember { FocusRequester() }
    // Only point focus at the first card while it's actually on screen: a FocusRequester that isn't
    // attached to anything crashes the app (this is what took ValFlix down in 0.1.27).
    var firstAttached by remember { mutableStateOf(false) }
    var rowFocused by remember { mutableStateOf(false) }
    // The card in this row that has focus (null when focus is elsewhere), to check a restore landed.
    var focusedKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(rowFocused) {
        // (Not while a card is about to take focus back: the row was just scrolled to it.)
        if (!rowFocused && restoreTo == null && (rowState.firstVisibleItemIndex > 0 || rowState.firstVisibleItemScrollOffset > 0)) {
            rowState.scrollToItem(0)
        }
    }
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
        Text(
            title, color = VF.Text, fontSize = l.rowTitle, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = l.edge, top = 4.dp),
        )
        LazyRow(
            state = rowState,
            contentPadding = PaddingValues(horizontal = l.edge, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(l.gap),
            modifier = Modifier
                .onPreviewKeyEvent { e ->
                    val handler = onVerticalKey
                    if (handler == null || e.type != KeyEventType.KeyDown) false
                    else when (e.key) {
                        Key.DirectionUp -> handler(true)
                        Key.DirectionDown -> handler(false)
                        else -> false
                    }
                }
                .onFocusChanged { rowFocused = it.hasFocus; if (!it.hasFocus) focusedKey = null }
                .focusProperties { enter = { if (firstAttached) firstCard else FocusRequester.Default } }
                .focusGroup(),
        ) {
            if (lists != null) itemsIndexed(lists.distinctBy { it.user + "/" + it.id }, key = { _, it -> "list:" + it.user + "/" + it.id }) { index, list ->
                if (index == 0) {
                    androidx.compose.runtime.DisposableEffect(Unit) {
                        firstAttached = true
                        onFirstCardAttached(true)
                        onDispose { firstAttached = false; onFirstCardAttached(false) }
                    }
                }
                val restore = restoreKey == "list:${list.user}/${list.id}"
                val requester = remember { FocusRequester() }
                val fr = when {
                    index == 0 -> firstCard
                    restore -> requester
                    else -> null
                }
                if (restore && fr != null) RestoreFocus(fr, "list \"${list.name}\" in \"$title\"", { rowFocused }, onRestored)
                ListTile(list, { onListClick(list) }, fr)
            }
            else itemsIndexed(shownCards, key = { _, it -> it.key() }) { index, item ->
                val restore = restoreTo != null && restoreTo == item.key()
                val requester = remember { FocusRequester() }
                // The first card always carries firstCard, even when it's also the card to come back to.
                val fr = when {
                    index == 0 -> firstCard
                    restore -> requester
                    else -> null
                }
                if (index == 0) {
                    androidx.compose.runtime.DisposableEffect(Unit) {
                        firstAttached = true
                        onFirstCardAttached(true)
                        onDispose { firstAttached = false; onFirstCardAttached(false) }
                    }
                }
                // Only once: a row that scrolls back to its start (or comes back on screen) later
                // must not pull focus back to this card. That's what sent Down back to a row's first card.
                if (restore && fr != null) RestoreFocus(fr, "\"${item.title}\" in \"$title\"", { focusedKey == item.key() }, onRestored)
                androidx.compose.runtime.CompositionLocalProvider(LocalCardContext provides LocalCardContext.current.copy(
                    direct = direct, cloud = cloud,
                    row = ExpandedRows.Row(title, { feed?.items?.toList() ?: items }, feed, direct, cloud, sortKey),
                )) {
                    val pick = { onPicked(index, rowState.firstVisibleItemIndex); onClick(item) }
                    val focused = { focusedKey = item.key(); onFocus(item) }
                    if (usePosters) PosterCard(item, l.posterWidth, pick, focused, fr)
                    else LandscapeCard(item, l.cardWidth, pick, focused, fr, progressOf(item))
                }
            }
            if (lists == null && feed?.loading == true) item(key = "__loading") {
                Box(
                    Modifier.width(if (usePosters) l.posterWidth else l.cardWidth).aspectRatio(if (usePosters) 2f / 3f else 16f / 9f),
                    contentAlignment = Alignment.Center,
                ) { Loading() }
            }
        }
    }
}

/**
 * A Trakt list as a tile: name, who made it, how many titles and likes. Always landscape,
 * whatever the card setting, and opens the list as a grid.
 */
@Composable
fun ListTile(
    list: com.adamsbuilds.valflix.accounts.TraktList,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
    onLongClick: (() -> Unit)? = { CardMenu.openList(list) },
) {
    val l = LocalLayout.current
    // Landscape card size for the current Small/Large setting, even when titles show as posters.
    val width = if (l.posters) l.posterWidth * 1.75f else l.cardWidth
    Focusable(onClick = onClick, focusRequester = focusRequester, onLongClick = onLongClick, modifier = Modifier.size(width, width * 0.5625f)) { focused ->
        Column(
            Modifier.fillMaxSize().background(if (focused) Color.White.copy(alpha = 0.25f) else VF.Glass).padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(list.name, color = VF.Text, fontSize = l.cardTitle, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Column {
                if (list.userName.isNotBlank()) Text("by ${list.userName}", color = VF.TextDim, fontSize = l.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val bits = listOfNotNull(
                    list.count.takeIf { it > 0 }?.let { "$it titles" },
                    list.likes.takeIf { it > 0 }?.let { "♥ $it" },
                )
                if (bits.isNotEmpty()) Text(bits.joinToString("  ·  "), color = VF.TextFaint, fontSize = l.small, maxLines = 1)
            }
        }
    }
}

@Composable
fun PillButton(
    text: String,
    icon: ImageVector? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    primary: Boolean = false,
) {
    val l = LocalLayout.current
    Focusable(onClick = onClick, modifier = modifier, shape = RoundedCornerShape(50), scale = 1.06f, focusRequester = focusRequester, ring = false) { focused ->
        // Focused = solid white. Everything else is see-through glass, so focus is never in doubt.
        val bg = when {
            focused -> Color.White
            primary -> Color.White.copy(alpha = 0.26f)
            else -> Color.White.copy(alpha = 0.14f)
        }
        val fg = if (focused) Color.Black else Color.White
        Row(
            Modifier.background(bg).padding(horizontal = 20.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(icon, null, tint = fg, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(text, color = fg, fontSize = l.button, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
fun GlassPanel(modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(18.dp), content: @Composable BoxScope.() -> Unit) {
    Box(modifier.clip(shape).background(VF.Glass).border(1.dp, VF.GlassBorder, shape), content = content)
}

@Composable
fun Badge(text: String, color: Color = VF.GlassStrong, textColor: Color = Color.White) {
    Text(
        text,
        color = textColor,
        fontSize = LocalLayout.current.small,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(5.dp)).background(color).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
fun Loading(modifier: Modifier = Modifier, label: String? = null) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp, modifier = Modifier.size(36.dp))
        if (label != null) {
            Spacer(Modifier.height(12.dp))
            Text(label, color = VF.TextDim, fontSize = LocalLayout.current.body)
        }
    }
}

@Composable
fun QrImage(text: String, size: Dp) {
    val bitmap = remember(text) {
        runCatching {
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 400, 400, mapOf(EncodeHintType.MARGIN to 1))
            val px = IntArray(m.width * m.height) { i -> if (m.get(i % m.width, i / m.width)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
            Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888).asImageBitmap()
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(bitmap, contentDescription = "QR code", modifier = Modifier.size(size).clip(RoundedCornerShape(12.dp)))
    }
}

/** Full-bleed artwork with the scrims that keep text readable over it. */
@Composable
fun BackdropLayer(url: String?, modifier: Modifier = Modifier, dim: Float = 0f) {
    Box(modifier.fillMaxSize().background(VF.Bg)) {
        if (url != null) {
            AsyncImage(
                model = url, contentDescription = null, contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 1f - dim },
            )
        }
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to VF.Bg.copy(alpha = 0.95f), 0.5f to VF.Bg.copy(alpha = 0.55f), 1f to Color.Transparent)))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.45f), 0.25f to Color.Transparent, 0.55f to VF.Bg.copy(alpha = 0.75f), 1f to VF.Bg)))
    }
}

/**
 * Text that fits in [maxLines]; when there's more, it slowly scrolls down to show the rest,
 * pauses, and starts over. [active] = false holds it at the top (e.g. an unfocused card).
 */
@Composable
fun AutoScrollText(
    text: String,
    color: Color,
    fontSize: androidx.compose.ui.unit.TextUnit,
    lineHeight: androidx.compose.ui.unit.TextUnit,
    maxLines: Int,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    /** Always take [maxLines] of height, so things around it never shift as the text changes. */
    fixedHeight: Boolean = false,
    textAlign: androidx.compose.ui.text.style.TextAlign = androidx.compose.ui.text.style.TextAlign.Start,
) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val maxHeight = with(density) { (lineHeight * maxLines).toDp() } + 2.dp
    val scroll = androidx.compose.foundation.rememberScrollState()
    // Not user-scrollable (enabled = false), so it never steals focus or D-pad presses.
    val sized = if (fixedHeight) modifier.height(maxHeight) else modifier.heightIn(max = maxHeight)
    Box(sized.clipToBounds().verticalScroll(scroll, enabled = false)) {
        Text(text, color = color, fontSize = fontSize, lineHeight = lineHeight, textAlign = textAlign)
    }
    LaunchedEffect(text, active, scroll.maxValue) {
        scroll.scrollTo(0)
        if (!active || scroll.maxValue <= 0) return@LaunchedEffect
        // About a line every two seconds: slow enough to read along.
        val pxPerSecond = with(density) { 8.dp.toPx() }
        while (true) {
            kotlinx.coroutines.delay(5000)
            val distance = scroll.maxValue
            scroll.animateScrollTo(distance, tween(durationMillis = ((distance / pxPerSecond) * 1000).toInt().coerceAtLeast(800), easing = androidx.compose.animation.core.LinearEasing))
            kotlinx.coroutines.delay(4000)
            scroll.animateScrollTo(0, tween(700))
        }
    }
}
