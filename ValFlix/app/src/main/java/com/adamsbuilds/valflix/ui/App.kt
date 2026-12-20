package com.adamsbuilds.valflix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.layout.padding
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.sp
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Shelf
import java.util.concurrent.ConcurrentHashMap

sealed interface Screen {
    val key: String

    data object Main : Screen { override val key = "main" }

    data class Detail(val type: MediaType, val id: Int) : Screen {
        override val key = "detail:${type.path}:$id"
    }

    /** [startOver]: ignore the resume point. [resumePercent]: a linked account's resume point, when ValFlix has none. */
    data class Sources(
        val details: Details, val episode: Episode?, val startOver: Boolean = false, val resumePercent: Float? = null,
        val autoStart: Boolean = false, val choose: Boolean = false,
        /** Choose source (show everything): no size, quality or best-of limits this time. */
        val everything: Boolean = false,
        /** Play from the ready window: plays this debrid's cloud copy straight away (a fresh search, not the open list). */
        val playCloud: String? = null,
    ) : Screen {
        override val key = "sources:${details.item.id}:${episode?.season}:${episode?.number}" + (playCloud?.let { "|cloud:$it" } ?: "")
    }

    /** A title's Info page: release by country, people, production, ratings and more. */
    data class Info(val type: MediaType, val id: Int) : Screen {
        override val key = "info:${type.path}:$id"
    }

    /** A movie collection's page (a box set): its films in order, how many you've watched, Play next. */
    data class Collection(val id: Int) : Screen {
        override val key = "collection:$id"
    }

    /** A cast member's page. */
    data class Person(val id: Int, val name: String) : Screen {
        override val key = "person:$id"
    }

    /** A row opened as a grid (Expand this row). */
    data class RowGrid(val rowKey: String) : Screen {
        override val key = "rowgrid:$rowKey"
    }

    /** A file in your debrid cloud that isn't matched to a title: played as it is. */
    data class CloudFile(val id: Int) : Screen {
        override val key = "cloudfile:$id"
    }

    /** A plain grid of items, e.g. one MDBList list. */
    data class Grid(val title: String, val sourceId: String) : Screen {
        override val key = "grid:$sourceId"
    }
}

class Nav(private val stack: SnapshotStateList<Screen>) {
    fun push(screen: Screen) {
        if (stack.lastOrNull()?.key != screen.key) stack.add(screen)
    }
    /** Pages to open fresh when you come back to them (set by [pushFresh]). */
    internal val freshOnReturn = java.util.Collections.synchronizedSet(HashSet<String>())
    /**
     * Opens [screen]; coming back, the page underneath starts fresh, as if just opened (a title page after
     * More Like This, a cast member or Info: its old spot there only confused).
     */
    fun pushFresh(screen: Screen) {
        stateKeys(stack).lastOrNull()?.let { freshOnReturn += it }
        push(screen)
    }
    /** Swaps the top screen for another (e.g. the next episode's sources). */
    fun replace(screen: Screen) {
        if (stack.size > 1) stack[stack.lastIndex] = screen else stack.add(screen)
    }
    /** The screen on top. */
    val top: Screen? get() = stack.lastOrNull()
    fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
    }
    /** Pages to show fresh the moment they're back on top (set by [backIfUnder]). */
    internal val freshNow = java.util.Collections.synchronizedSet(HashSet<String>())
    /**
     * If [screen] is the page right under this one, goes back to it instead of opening a second copy
     * (Highlander III → its collection → Highlander III). [fresh]: it comes back at the top, as if just
     * opened; otherwise it keeps its place. Returns false when it isn't underneath (open it as usual).
     */
    fun backIfUnder(screen: Screen, fresh: Boolean = false): Boolean {
        if (stack.size < 2 || stack[stack.lastIndex - 1].key != screen.key) return false
        if (fresh) stateKeys(stack)[stack.lastIndex - 1].let { freshNow += it }
        back()
        return true
    }
    /** A title's page; a debrid cloud file that isn't matched to a title (negative id) plays straight away. */
    fun open(item: MediaItem) = push(if (item.id < 0) Screen.CloudFile(item.id) else Screen.Detail(item.type, item.id))
}

val LocalNav = staticCompositionLocalOf<Nav> { error("No Nav") }

/**
 * Each page's own key for its saved place: the same page can be open twice (a title, its collection, then
 * that title again from the collection), and the second copy used to take on the first one's saved place
 * (scrolled down to the collection, focus on its button), which looked like being sent back. Each copy now
 * has its own ("detail:movie:9069#0", "…#1").
 */
fun stateKeys(stack: List<Screen>): List<String> =
    stack.mapIndexed { i, s -> s.key + "#" + (0 until i).count { stack[it].key == s.key } }

/** Small process-wide cache so going back to a tab doesn't refetch account rows. */
object UiCache {
    private val shelves = ConcurrentHashMap<String, Pair<Long, List<Shelf>>>()
    fun get(key: String, maxAgeMs: Long = 10 * 60_000L): List<Shelf>? =
        shelves[key]?.takeIf { System.currentTimeMillis() - it.first < maxAgeMs }?.second
    fun put(key: String, value: List<Shelf>) { shelves[key] = System.currentTimeMillis() to value }
    fun clear() = shelves.clear()
    fun clearPrefix(prefix: String) { shelves.keys.removeAll { it.startsWith(prefix) } }
}

@Composable
fun App() {
    val stack = remember { mutableStateListOf<Screen>(Screen.Main) }
    val nav = remember { Nav(stack) }
    val holder = rememberSaveableStateHolder()

    BackHandler(enabled = stack.size > 1) { nav.back() }

    // A page you closed opens fresh next time (at the top, focus where a new one puts it). One that's
    // still underneath (you went on to its Info, collection, sources or a cast member) keeps its place.
    val keys = stateKeys(stack)
    val open = keys.toSet()
    val kept = remember { HashSet<String>() }
    LaunchedEffect(open) {
        (kept - open).forEach { if (!it.startsWith(Screen.Main.key + "#")) holder.removeState(it) }
        kept.retainAll(open)
        kept.addAll(open)
        // Pages under the top one that are to open fresh when you come back to them: their saved place goes now.
        val top = keys.last()
        nav.freshOnReturn.toList().filter { it != top }.forEach { holder.removeState(it); nav.freshOnReturn -= it }
    }

    // Opened from the TV's home row, TV search or a link: show that title; a search goes to Search.
    val launch = com.adamsbuilds.valflix.tv.Launch.request
    LaunchedEffect(launch) {
        when (launch) {
            is com.adamsbuilds.valflix.tv.LaunchRequest.OpenItem -> {
                com.adamsbuilds.valflix.tv.Launch.request = null
                nav.push(Screen.Detail(launch.type, launch.id))
            }
            is com.adamsbuilds.valflix.tv.LaunchRequest.Search -> while (stack.size > 1) stack.removeAt(stack.lastIndex)
            null -> {}
        }
    }

    CompositionLocalProvider(LocalNav provides nav) {
        Box(Modifier.fillMaxSize().background(VF.Bg)) {
            val top = stack.last()
            if (nav.freshNow.remove(keys.last())) holder.removeState(keys.last())
            holder.SaveableStateProvider(keys.last()) {
                when (top) {
                    is Screen.Main -> MainScreen()
                    is Screen.Detail -> DetailsScreen(top.type, top.id)
                    is Screen.Sources -> SourcesScreen(top.details, top.episode, top.startOver, top.resumePercent, top.autoStart, top.choose, top.everything, top.playCloud)
                    is Screen.Grid -> GridScreen(top.title, top.sourceId)
                    is Screen.CloudFile -> CloudFileScreen(top.id)
                    is Screen.RowGrid -> RowGridScreen(top.rowKey)
                    is Screen.Person -> PersonScreen(top.id, top.name)
                    is Screen.Info -> InfoScreen(top.type, top.id)
                    is Screen.Collection -> CollectionScreen(top.id)
                }
            }
            UpdatePrompt()
            CrashNotice()
            CardMenuHost()
            QuickPlayHost()
            CloudDownloadsHost()
            if (ExitPrompt.visible) {
                val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
                ConfirmDialog(
                    "Exit ValFlix?", "You held Back. Exit the app?", "Exit",
                    onConfirm = { ExitPrompt.visible = false; activity?.let { ExitPrompt.closeCompletely(it) } },
                    onDismiss = { ExitPrompt.visible = false },
                )
            }
        }
    }
}

/** After a crash, shows what went wrong once, so it can be photographed and sent over. */
@Composable
private fun CrashNotice() {
    val context = androidx.compose.ui.platform.LocalContext.current
    var report by remember { mutableStateOf(com.adamsbuilds.valflix.CrashLog.read(context)) }
    val text = report ?: return
    val close = { com.adamsbuilds.valflix.CrashLog.clear(context); report = null }
    val okFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    VfDialog(onDismiss = close) {
        androidx.compose.material3.Text("ValFlix closed unexpectedly", color = VF.Text, fontSize = 22.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
        androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
        androidx.compose.material3.Text("Press Send log to send it to the developer, or take a photo of this.", color = VF.TextDim, fontSize = 15.sp)
        androidx.compose.foundation.layout.Spacer(Modifier.height(12.dp))
        // The report scrolls: press Up from OK to get into it, then Up/Down to move through it.
        val scroll = androidx.compose.foundation.rememberScrollState()
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        var boxFocused by remember { mutableStateOf(false) }
        val step = with(androidx.compose.ui.platform.LocalDensity.current) { 90.dp.toPx() }
        androidx.compose.foundation.layout.Box(
            Modifier
                .heightIn(max = 300.dp)
                .border(if (boxFocused) 2.dp else 1.dp, if (boxFocused) androidx.compose.ui.graphics.Color.White else VF.GlassBorder, androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                .onFocusChanged { boxFocused = it.isFocused }
                .onPreviewKeyEvent { e ->
                    if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (e.key) {
                        androidx.compose.ui.input.key.Key.DirectionDown ->
                            if (scroll.value < scroll.maxValue) { scope.launch { scroll.animateScrollBy(step) }; true } else false
                        androidx.compose.ui.input.key.Key.DirectionUp ->
                            if (scroll.value > 0) { scope.launch { scroll.animateScrollBy(-step) }; true } else false
                        else -> false
                    }
                }
                .focusable()
                .verticalScroll(scroll)
                .padding(8.dp)
        ) {
            androidx.compose.material3.Text(
                text.trimEnd(),
                color = VF.Text, fontSize = 11.sp, lineHeight = 14.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            )
        }
        androidx.compose.foundation.layout.Spacer(Modifier.height(6.dp))
        androidx.compose.material3.Text(
            if (boxFocused) "Up / Down scrolls the report" else "Press Up to scroll through the whole report",
            color = VF.TextFaint, fontSize = 13.sp,
        )
        androidx.compose.foundation.layout.Spacer(Modifier.height(12.dp))
        var sendLog by remember { mutableStateOf(false) }
        androidx.compose.foundation.layout.Row {
            PillButton("OK", onClick = close, focusRequester = okFocus, primary = true)
            androidx.compose.foundation.layout.Spacer(Modifier.width(12.dp))
            PillButton("Send log", onClick = { sendLog = true })
        }
        if (sendLog) SendLogDialog { sendLog = false; close() }
        RequestFocusOnce(okFocus)
    }
}

/** Holding Back anywhere asks whether to exit (a normal press never exits). */
object ExitPrompt {
    var visible by mutableStateOf(false)

    /** Set when Exit was chosen: the app's process ends once its screen has closed. */
    @Volatile var exiting = false
        private set

    /**
     * Exit: a full close, not just the screen. The screen closes and leaves recent apps (Android saves
     * settings waiting to be written as it closes), then the main screen ends the app's process, so the
     * next open is a fresh start rather than the old session, still in memory, coming back.
     */
    fun closeCompletely(activity: android.app.Activity) {
        com.adamsbuilds.valflix.core.AppLog.i("app", "exit: closing ValFlix completely")
        exiting = true
        activity.finishAndRemoveTask()
    }
}
