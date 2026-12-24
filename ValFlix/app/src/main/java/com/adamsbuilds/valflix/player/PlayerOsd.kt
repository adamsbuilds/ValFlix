package com.adamsbuilds.valflix.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.Tmdb

enum class OsdButton(val label: String) {
    PLAY("Play"), EPISODES("Episodes"), SOURCES("Sources"), AUDIO("Audio"), SUBS("Subtitles"), VIDEO("Video"), INFO("Info"), NEXT("Next Episode")
}

enum class Zone { SKIP, SEEK, BUTTONS }

/** One source in the Sources panel: the release, its details line, and whether it's the one playing. */
data class SourceOption(val title: String, val detail: String, val current: Boolean)

/** One audio or subtitle choice in the Audio & Subtitles panel. */
data class TrackOption(val label: String, val detail: String, val groupIndex: Int, val trackIndex: Int, val selected: Boolean, val section: String? = null, val enabled: Boolean = true)

/** Everything the on-screen controls draw; the activity changes it in response to keys/taps. */
class OsdState {
    var visible by mutableStateOf(false)
    var zone by mutableStateOf(Zone.SEEK)
    var button by mutableIntStateOf(0)
    var buttons by mutableStateOf(listOf(OsdButton.PLAY, OsdButton.AUDIO, OsdButton.SUBS, OsdButton.VIDEO))
    var position by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)
    var buffered by mutableLongStateOf(0L)
    var playing by mutableStateOf(false)
    var buffering by mutableStateOf(true)
    /** Loading page (autoplay): over everything until the video's first frame (title, line under it, backdrop). */
    var loading by mutableStateOf<Triple<String, String, String?>?>(null)
    /** Where Left/Right have moved the bar to; applied when they stop. */
    var scrubTo by mutableStateOf<Long?>(null)

    var title by mutableStateOf("")
    var subtitle by mutableStateOf("")
    var touch by mutableStateOf(false)

    /** "Skip intro" / "Skip recap" while one is on screen. */
    var skipLabel by mutableStateOf<String?>(null)
    /** How much of the Skip button's time on screen has passed (0..1); it fills up like the next-episode countdown. */
    var skipProgress by mutableFloatStateOf(0f)

    /** The age rating and content warnings shown in the top left as playback starts (null: not showing). */
    var guide by mutableStateOf<ContentGuide?>(null)

    /** A heads-up with "OK: Try another source" (e.g. no dub in this anime file). */
    var notice by mutableStateOf<String?>(null)

    /** Next episode card. */
    var nextCard by mutableStateOf<Episode?>(null)
    var nextCountdown by mutableIntStateOf(10)
    var nextTotal by mutableIntStateOf(10)
    /** 0 = Watch credits, 1 = Next episode */
    var nextFocus by mutableIntStateOf(1)

    /** Casting (phones): the device list, and what's playing on the device once one is picked. */
    var castOpen by mutableStateOf(false)
    var castSearching by mutableStateOf(false)
    var castDevices by mutableStateOf<List<com.adamsbuilds.valflix.cast.CastDevice>>(emptyList())
    /** "Connecting to …" while a device is being started. */
    var castBusy by mutableStateOf<String?>(null)
    var casting by mutableStateOf<com.adamsbuilds.valflix.cast.CastDevice?>(null)
    var castCanSeek by mutableStateOf(true)
    var castPos by mutableLongStateOf(0L)
    var castDur by mutableLongStateOf(0L)
    var castPlaying by mutableStateOf(true)

    /** The time, top right with the controls (Settings › Appearance › Clock; not on phones and tablets). */
    var clock by mutableStateOf(false)
    /** "Are you still watching?" (the next episode waits for an answer); 0 = Continue, 1 = Back. */
    var stillWatching by mutableStateOf<Episode?>(null)
    var stillFocus by mutableIntStateOf(0)

    /** Side panels. */
    var tracksOpen by mutableStateOf(false)
    var audio by mutableStateOf<List<TrackOption>>(emptyList())
    var subs by mutableStateOf<List<TrackOption>>(emptyList())
    /** Speed and audio sync choices (third column). */
    /** Video panel: Picture and Speed. */
    var playback by mutableStateOf<List<TrackOption>>(emptyList())
    /** Audio panel, under the tracks: Sound and Audio sync. */
    var audioExtra by mutableStateOf<List<TrackOption>>(emptyList())
    var trackColumn by mutableIntStateOf(0)
    var trackRow by mutableIntStateOf(0)

    var episodesOpen by mutableStateOf(false)
    // Sources panel: switch to another source without leaving the player.
    var sourcesOpen by mutableStateOf(false)
    var srcList by mutableStateOf<List<SourceOption>>(emptyList())
    var srcIndex by mutableIntStateOf(0)
    /** The row being switched to (its link is being fetched), or -1. */
    var srcBusy by mutableIntStateOf(-1)
    // Info panel: everything about what's playing, refreshed while it's open; [infoRow] is the scroll spot.
    var infoOpen by mutableStateOf(false)
    var info by mutableStateOf<List<InfoSection>>(emptyList())
    var infoRow by mutableIntStateOf(0)
    /** Phones: the "+30s" bubble while double-tap skipping: direction (-1/1) and seconds so far. */
    var seekBubble by mutableStateOf<Pair<Int, Int>?>(null)
    // Subtitle search (OpenSubtitles): results, which row, and what's happening.
    var subsOpen by mutableStateOf(false)
    var subsList by mutableStateOf<List<SourceOption>>(emptyList())
    var subsIndex by mutableIntStateOf(0)
    /** "Searching…", "Nothing found", an error; null once there are results. */
    var subsStatus by mutableStateOf<String?>(null)
    /** The row being downloaded, or -1. */
    var subsBusy by mutableIntStateOf(-1)
    var epSeason by mutableIntStateOf(1)
    var epSeasons by mutableStateOf<List<Int>>(emptyList())
    var epList by mutableStateOf<List<Episode>>(emptyList())
    var epIndex by mutableIntStateOf(0)
    var epCurrent by mutableStateOf<Episode?>(null)
}

class OsdActions(
    val toggleVisible: () -> Unit,
    val button: (OsdButton) -> Unit,
    val seekFraction: (Float, Boolean) -> Unit,
    val skip: () -> Unit,
    val nextChoice: (Int) -> Unit,
    val pickTrack: (Int, Int) -> Unit,
    val pickEpisode: (Int) -> Unit,
    val season: (Int) -> Unit,
    val closePanels: () -> Unit,
    val back: () -> Unit,
    val anotherSource: () -> Unit = {},
    val pickSource: (Int) -> Unit = {},
    val pickSub: (Int) -> Unit = {},
    /** Phones: [taps] more taps on one side (-1 back, 1 forward), 30 seconds each. */
    val seekTap: (dir: Int, taps: Int) -> Unit = { _, _ -> },
    /** "Are you still watching?": 0 = Continue watching, 1 = Back. */
    val stillChoice: (Int) -> Unit = {},
    /** Casting (phones): open the device list, pick one, and the controls while casting. */
    val openCast: () -> Unit = {},
    val pickCast: (Int) -> Unit = {},
    /** "toggle", "back", "fwd" or "stop". */
    val castControl: (String) -> Unit = {},
    val castSeek: (Float) -> Unit = {},
    /** "Add a Roku by IP address" (for when it isn't found). */
    val addRoku: () -> Unit = {},
)

fun formatTime(ms: Long): String {
    val s = (ms.coerceAtLeast(0)) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private fun Modifier.tap(action: () -> Unit) = composed {
    val current by androidx.compose.runtime.rememberUpdatedState(action)
    pointerInput(Unit) { detectTapGestures { current() } }
}

/**
 * Phones and tablets: double-tap the left or right third to skip 30 seconds back or forward; each
 * further tap on that side within a second adds 30 more (like YouTube). Single taps and the middle
 * show or hide the controls as before.
 */
private fun Modifier.touchTaps(st: OsdState, act: OsdActions) = composed {
    val state by androidx.compose.runtime.rememberUpdatedState(st)
    val actions by androidx.compose.runtime.rememberUpdatedState(act)
    var lastSide by remember { mutableIntStateOf(0) }
    var lastAt by remember { mutableStateOf(0L) }
    pointerInput(Unit) {
        fun side(x: Float) = when { x < size.width * 0.35f -> -1; x > size.width * 0.65f -> 1; else -> 0 }
        fun skipping(s: Int) = s != 0 && s == lastSide && System.currentTimeMillis() - lastAt < 1000
        detectTapGestures(
            onTap = { o ->
                val s = side(o.x)
                if (skipping(s)) { lastAt = System.currentTimeMillis(); actions.seekTap(s, 1) } else actions.toggleVisible()
            },
            onDoubleTap = { o ->
                val s = side(o.x)
                if (s == 0 || !state.touch) { actions.toggleVisible(); return@detectTapGestures }
                // Two taps: the first skip, or two more on top of one already going.
                actions.seekTap(s, if (skipping(s)) 2 else 1)
                lastSide = s
                lastAt = System.currentTimeMillis()
            },
        )
    }
}

@Composable
fun PlayerOverlay(st: OsdState, act: OsdActions) {
    Box(Modifier.fillMaxSize().then(if (st.touch) Modifier.touchTaps(st, act) else Modifier.tap(act.toggleVisible))) {
        st.seekBubble?.let { (dir, secs) ->
            Box(
                Modifier.align(if (dir < 0) Alignment.CenterStart else Alignment.CenterEnd).fillMaxHeight().fillMaxWidth(0.35f)
                    .clip(if (dir < 0) RoundedCornerShape(topEnd = 400.dp, bottomEnd = 400.dp) else RoundedCornerShape(topStart = 400.dp, bottomStart = 400.dp))
                    .background(Color.White.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    GlyphIcon(if (dir < 0) Glyph.BACK30 else Glyph.FWD30, Color.White, 40.dp)
                    Text("${if (dir < 0) "−" else "+"}${secs}s", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        AnimatedVisibility(st.visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                // Top: title
                Box(
                    Modifier.fillMaxWidth().height(120.dp)
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent)))
                ) {
                    // Near the top of the TV-safe area (about 5% of the screen).
                    Row(Modifier.fillMaxWidth().padding(start = 48.dp, end = 48.dp, top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (st.touch) {
                            Box(Modifier.size(44.dp).clip(CircleShape).tap(act.back), contentAlignment = Alignment.Center) {
                                GlyphIcon(Glyph.BACK, Color.White, 26.dp)
                            }
                            Spacer(Modifier.width(12.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(st.title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (st.subtitle.isNotBlank()) Text(st.subtitle, color = Color.White.copy(alpha = 0.75f), fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (st.clock && !st.touch) com.adamsbuilds.valflix.ui.Clock(Modifier.align(Alignment.Top).padding(start = 24.dp))
                        // Phones and tablets: Cast and Info sit up here, opposite the back arrow.
                        if (st.touch) {
                            Spacer(Modifier.width(12.dp))
                            Box(Modifier.size(44.dp).clip(CircleShape).tap(act.openCast), contentAlignment = Alignment.Center) {
                                GlyphIcon(Glyph.CAST, Color.White, 26.dp)
                            }
                            Spacer(Modifier.width(4.dp))
                            Box(Modifier.size(44.dp).clip(CircleShape).tap { act.button(OsdButton.INFO) }, contentAlignment = Alignment.Center) {
                                GlyphIcon(Glyph.INFO, Color.White, 26.dp)
                            }
                        }
                    }
                }
                // Bottom: seekbar + buttons
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))))
                        .padding(start = 48.dp, end = 48.dp, top = 56.dp, bottom = 18.dp)
                ) {
                    SeekBar(st, act)
                    Spacer(Modifier.height(18.dp))
                    // If the labelled buttons don't fit across (a narrow phone, portrait), they drop to icons only.
                    SubcomposeLayout { constraints ->
                        fun row(iconOnly: Boolean) = @Composable {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                st.buttons.forEachIndexed { i, b ->
                                    OsdButtonView(b, st.playing, st.zone == Zone.BUTTONS && st.button == i, iconOnly) { act.button(b) }
                                }
                            }
                        }
                        val full = subcompose("full", row(false)).map { it.measure(constraints.copy(minWidth = 0, maxWidth = androidx.compose.ui.unit.Constraints.Infinity)) }
                        val fits = full.maxOfOrNull { it.width }?.let { it <= constraints.maxWidth } ?: true
                        val shown = if (fits || !st.touch) full else subcompose("icons", row(true)).map { it.measure(constraints.copy(minWidth = 0)) }
                        val h = shown.maxOfOrNull { it.height } ?: 0
                        layout(constraints.maxWidth, h) { shown.forEach { it.place(0, 0) } }
                    }
                }
            }
        }

        if (st.buffering && st.scrubTo == null) {
            Box(Modifier.align(Alignment.Center)) { Spinner() }
        }

        // Skip intro: bottom right, focused while the controls are hidden. While the controls are hidden
        // it fills up as its time runs out (like the next-episode countdown), then fades away.
        val skipShown = st.skipLabel != null && st.nextCard == null && !st.tracksOpen && !st.episodesOpen && !st.sourcesOpen && !st.subsOpen && !st.infoOpen
        var lastSkipLabel by androidx.compose.runtime.remember { mutableStateOf("Skip Intro") }
        st.skipLabel?.let { lastSkipLabel = it }
        androidx.compose.animation.AnimatedVisibility(
            visible = skipShown,
            enter = androidx.compose.animation.fadeIn(tween(250)),
            exit = androidx.compose.animation.fadeOut(tween(600)),
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 48.dp, bottom = if (st.visible) 150.dp else 40.dp),
        ) {
            val focused = !st.visible || st.zone == Zone.SKIP
            val timing = !st.visible
            val fill = Color.White
            Box(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        when {
                            focused && timing -> Color.White.copy(alpha = 0.55f)
                            focused -> Color.White
                            else -> Color.Black.copy(alpha = 0.55f)
                        }
                    )
                    .drawBehind { if (timing && focused) drawRect(fill, size = Size(size.width * st.skipProgress, size.height)) }
                    .border(1.5.dp, Color.White.copy(alpha = 0.8f), RoundedCornerShape(8.dp))
                    .tap(act.skip)
                    .padding(horizontal = 22.dp, vertical = 12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    GlyphIcon(Glyph.NEXT, if (focused) Color.Black else Color.White, 18.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(lastSkipLabel, color = if (focused) Color.Black else Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Content warnings as playback starts: top left, gone after a few seconds or as soon as the controls
        // come up (and not back again for this play).
        LaunchedEffect(st.visible) { if (st.visible) st.guide = null }
        androidx.compose.animation.AnimatedVisibility(
            visible = st.guide != null && !st.visible && st.nextCard == null,
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(400)),
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(500)),
            modifier = Modifier.align(Alignment.TopStart).padding(start = 48.dp, top = 32.dp),
        ) {
            var shown by remember { mutableStateOf<ContentGuide?>(null) }
            st.guide?.let { shown = it }
            shown?.let { g -> ContentGuideBox(g) }
        }

        // Heads-up (e.g. no dub in this file): top right, OK tries another source.
        st.notice?.let { text ->
            if (!st.visible && st.nextCard == null && !st.tracksOpen && !st.episodesOpen && !st.sourcesOpen && !st.subsOpen) {
                Column(
                    Modifier.align(Alignment.TopEnd)
                        .padding(end = 48.dp, top = 28.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black.copy(alpha = 0.7f))
                        .border(1.5.dp, Color.White.copy(alpha = 0.8f), RoundedCornerShape(10.dp))
                        .tap(act.anotherSource)
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                ) {
                    Text(text, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(if (st.touch) "Tap to try another source" else "Press OK to try another source", color = Color.White.copy(alpha = 0.75f), fontSize = 15.sp)
                }
            }
        }

        st.nextCard?.let { ep -> if (!st.visible && st.stillWatching == null) NextCard(st, ep, act, Modifier.align(Alignment.BottomEnd)) }
        st.stillWatching?.let { ep -> StillWatching(st, ep, act) }

        if (st.tracksOpen) TracksPanel(st, act)
        if (st.episodesOpen) EpisodesPanel(st, act)
        if (st.sourcesOpen) SourcesPanel(st, act)
        if (st.subsOpen) SubsPanel(st, act)
        if (st.infoOpen) InfoPanel(st, act)
        if (st.castOpen) CastPanel(st, act)
        st.casting?.let { CastingScreen(st, it, act) }
    }
}

@Composable
private fun CastPanel(st: OsdState, act: OsdActions) {
    PanelFrame("Cast to", act) {
        Text(
            "TVs, Rokus and Chromecasts on your Wi-Fi. The video plays from the device's own connection.",
            color = Color.White.copy(alpha = 0.6f), fontSize = 14.sp,
        )
        Spacer(Modifier.height(10.dp))
        st.castBusy?.let {
            Text(it, color = Color.White, fontSize = 16.sp)
            Spacer(Modifier.height(10.dp))
        }
        if (st.castDevices.isEmpty()) {
            Text(
                if (st.castSearching) "Looking for devices…" else "Nothing found. Check the TV is on and on the same Wi-Fi.",
                color = Color.White.copy(alpha = 0.8f), fontSize = 15.sp,
            )
        }
        LazyColumn {
            itemsIndexed(st.castDevices) { i, d ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp))
                        .background(Color.White.copy(alpha = 0.08f))
                        .tap { act.pickCast(i) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlyphIcon(Glyph.CAST, Color.White, 22.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(d.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOf(d.kind.label, d.manufacturer).filter { it.isNotBlank() }.distinct().joinToString("  ·  "),
                            color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp, maxLines = 1,
                        )
                    }
                }
            }
            if (st.castSearching && st.castDevices.isNotEmpty()) item {
                Text("Still looking…", color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            }
            item {
                Text(
                    "Roku not listed? Add it by IP address",
                    color = Color.White.copy(alpha = 0.85f), fontSize = 15.sp,
                    modifier = Modifier.padding(top = 10.dp).clip(RoundedCornerShape(8.dp)).tap(act.addRoku).padding(vertical = 10.dp, horizontal = 4.dp),
                )
                Text(
                    "The Roku shows it under Settings › Network › About. Also set Settings › System › Advanced system settings › Control by mobile apps to Enabled.",
                    color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp,
                )
            }
        }
    }
}

/** While casting: the phone becomes the remote. */
@Composable
private fun CastingScreen(st: OsdState, device: com.adamsbuilds.valflix.cast.CastDevice, act: OsdActions) {
    Box(Modifier.fillMaxSize().background(Color(0xF20B0B0E)).tap { }) {
        Box(Modifier.padding(start = 24.dp, top = 18.dp).size(44.dp).clip(CircleShape).tap(act.back), contentAlignment = Alignment.Center) {
            GlyphIcon(Glyph.BACK, Color.White, 26.dp)
        }
        Column(
            Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            GlyphIcon(Glyph.CAST, Color.White.copy(alpha = 0.8f), 40.dp)
            Spacer(Modifier.height(10.dp))
            Text("Casting to ${device.name}", color = Color.White.copy(alpha = 0.75f), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            Text(st.title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (st.subtitle.isNotBlank()) Text(st.subtitle, color = Color.White.copy(alpha = 0.7f), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(22.dp))
            // Progress (tap along it to jump, where the device allows it).
            val frac = if (st.castDur > 0) (st.castPos.toFloat() / st.castDur).coerceIn(0f, 1f) else 0f
            Box(
                Modifier.fillMaxWidth().height(24.dp).then(
                    if (st.castCanSeek) Modifier.pointerInput(Unit) { detectTapGestures { o -> act.castSeek((o.x / size.width).coerceIn(0f, 1f)) } } else Modifier
                ),
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.25f)))
                Box(Modifier.fillMaxWidth(frac).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color.White))
            }
            Row(Modifier.fillMaxWidth()) {
                Text(formatTime(st.castPos), color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                if (st.castDur > 0) Text(formatTime(st.castDur), color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(22.dp), verticalAlignment = Alignment.CenterVertically) {
                if (st.castCanSeek) Box(Modifier.size(52.dp).clip(CircleShape).tap { act.castControl("back") }, contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.BACK30, Color.White, 30.dp)
                }
                Box(Modifier.size(64.dp).clip(CircleShape).background(Color.White).tap { act.castControl("toggle") }, contentAlignment = Alignment.Center) {
                    GlyphIcon(if (st.castPlaying) Glyph.PAUSE else Glyph.PLAY, Color.Black, 30.dp)
                }
                if (st.castCanSeek) Box(Modifier.size(52.dp).clip(CircleShape).tap { act.castControl("fwd") }, contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.FWD30, Color.White, 30.dp)
                }
            }
            if (!st.castCanSeek) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "This device can't jump to a point in the video. Use its own remote to fast-forward.",
                    color = Color.White.copy(alpha = 0.55f), fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            Spacer(Modifier.height(22.dp))
            Box(
                Modifier.clip(RoundedCornerShape(22.dp)).background(Color.White.copy(alpha = 0.14f))
                    .tap { act.castControl("stop") }.padding(horizontal = 22.dp, vertical = 11.dp),
            ) { Text("Stop casting", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
private fun SeekBar(st: OsdState, act: OsdActions) {
    val focused = st.zone == Zone.SEEK
    val dur = st.duration.coerceAtLeast(1)
    val shown = st.scrubTo ?: st.position
    val frac = (shown.toFloat() / dur).coerceIn(0f, 1f)
    val buf = (st.buffered.toFloat() / dur).coerceIn(0f, 1f)
    var dragFrac by androidx.compose.runtime.remember { mutableFloatStateOf(-1f) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BoxWithConstraints(
                Modifier.weight(1f).height(28.dp)
                    .pointerInput(st.duration) {
                        detectTapGestures { o -> act.seekFraction((o.x / size.width).coerceIn(0f, 1f), true) }
                    }
                    .pointerInput(st.duration) {
                        detectHorizontalDragGestures(
                            onDragEnd = { if (dragFrac >= 0) act.seekFraction(dragFrac, true); dragFrac = -1f },
                            onDragCancel = { dragFrac = -1f },
                        ) { change, _ ->
                            dragFrac = (change.position.x / size.width).coerceIn(0f, 1f)
                            act.seekFraction(dragFrac, false)
                        }
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                // Time bubble over the thumb while scrubbing: drawn above the bar, so it takes no room when hidden.
                if (st.scrubTo != null) {
                    val x = (maxWidth * frac - 36.dp).coerceIn(0.dp, maxWidth - 72.dp)
                    Box(
                        Modifier.offset(x = x, y = (-30).dp).width(72.dp).clip(RoundedCornerShape(6.dp)).background(Color.White).padding(vertical = 3.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text(formatTime(shown), color = Color.Black, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
                }
                val h = if (focused) 6.dp else 4.dp
                Box(Modifier.fillMaxWidth().height(h).clip(RoundedCornerShape(3.dp)).background(Color.White.copy(alpha = 0.22f)))
                Box(Modifier.fillMaxWidth(buf).height(h).clip(RoundedCornerShape(3.dp)).background(Color.White.copy(alpha = 0.4f)))
                Box(Modifier.fillMaxWidth(frac).height(h).clip(RoundedCornerShape(3.dp)).background(Color(0xFFE50914)))
                val thumb = if (focused) 18.dp else 12.dp
                Box(
                    Modifier.offset(x = (maxWidth * frac - thumb / 2).coerceAtLeast(0.dp))
                        .size(thumb).clip(CircleShape).background(Color(0xFFE50914))
                        .border(if (focused) 2.dp else 0.dp, Color.White, CircleShape)
                )
            }
            Spacer(Modifier.width(16.dp))
            Text(
                if (st.duration > 0) formatTime(st.duration - shown) else "--:--",
                color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium,
            )
        }
        Text(formatTime(shown), color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
private fun OsdButtonView(b: OsdButton, playing: Boolean, focused: Boolean, iconOnly: Boolean = false, onTap: () -> Unit) {
    val fg = if (focused) Color.Black else Color.White
    val glyph = when (b) {
        OsdButton.PLAY -> if (playing) Glyph.PAUSE else Glyph.PLAY
        OsdButton.EPISODES -> Glyph.EPISODES
        OsdButton.SOURCES -> Glyph.SOURCES
        OsdButton.AUDIO -> Glyph.AUDIO
        OsdButton.SUBS -> Glyph.SUBS
        OsdButton.VIDEO -> Glyph.VIDEO
        OsdButton.NEXT -> Glyph.NEXT
        OsdButton.INFO -> Glyph.INFO
    }
    // Play/Pause, Audio, Subtitles, Video and Info are icon-only, and nothing grows on focus, so the
    // row never shifts. A focused icon shows its name just above it (TV; touch has no focus).
    val iconButton = b in ICON_ONLY
    val labelled = !iconButton && !iconOnly
    Box {
        Row(
            Modifier.height(46.dp).clip(RoundedCornerShape(23.dp))
                .background(if (focused) Color.White else Color.White.copy(alpha = 0.12f))
                .tap(onTap)
                .padding(horizontal = if (labelled) 18.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphIcon(glyph, fg, 24.dp)
            if (labelled) {
                Spacer(Modifier.width(8.dp))
                Text(b.label, color = fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
        if (focused && iconButton && b != OsdButton.PLAY) {
            Text(
                b.label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                modifier = Modifier.align(Alignment.TopCenter).offset(y = (-24).dp).wrapContentWidth(unbounded = true),
            )
        }
    }
}

@Composable
private fun NextCard(st: OsdState, ep: Episode, act: OsdActions, modifier: Modifier) {
    Row(
        modifier.padding(end = 48.dp, bottom = 48.dp).width(560.dp)
            .clip(RoundedCornerShape(14.dp)).background(Color(0xE6141418))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            Tmdb.img(ep.stillPath, "w300"), null, contentScale = ContentScale.Crop,
            modifier = Modifier.width(170.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = 0.08f)),
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text("Next Episode", color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
            Text("S${ep.season} E${ep.number}  ·  ${ep.name}", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val creditsFocused = st.nextFocus == 0
                Box(
                    Modifier.height(40.dp).clip(RoundedCornerShape(20.dp))
                        .background(if (creditsFocused) Color.White else Color.White.copy(alpha = 0.14f))
                        .tap { act.nextChoice(0) }.padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) { Text("Watch Credits", color = if (creditsFocused) Color.Black else Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                val nextFocused = st.nextFocus == 1
                val progress = 1f - st.nextCountdown.toFloat() / st.nextTotal.coerceAtLeast(1)
                val fill = if (nextFocused) Color.White else Color.White.copy(alpha = 0.3f)
                Box(
                    Modifier.height(40.dp).clip(RoundedCornerShape(20.dp))
                        .background(if (nextFocused) Color.White.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.14f))
                        // fills up as the countdown runs out
                        .drawBehind { drawRect(fill, size = Size(size.width * progress.coerceIn(0f, 1f), size.height)) }
                        .tap { act.nextChoice(1) },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        GlyphIcon(Glyph.PLAY, if (nextFocused) Color.Black else Color.White, 18.dp)
                        Spacer(Modifier.width(6.dp))
                        Text("Next Episode in ${st.nextCountdown}", color = if (nextFocused) Color.Black else Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}


/** Netflix-style: the next episode waits until someone says they're still there. */
@Composable
private fun StillWatching(st: OsdState, ep: Episode, act: OsdActions) {
    // Nearly black, with a window of its own: credits behind it don't show through the words.
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.88f)).tap { }, contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(24.dp).clip(RoundedCornerShape(20.dp)).background(Color(0xFF1B1D26))
                .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(20.dp)).padding(horizontal = 40.dp, vertical = 32.dp),
        ) {
            Text("Are you still watching?", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text(
                "Next: S${ep.season} E${ep.number}  ·  ${ep.name}", color = Color.White.copy(alpha = 0.75f), fontSize = 17.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(24.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                listOf("Continue Watching", "Back").forEachIndexed { i, label ->
                    val focused = st.stillFocus == i && !st.touch
                    val primary = i == 0
                    Box(
                        Modifier.height(46.dp).clip(RoundedCornerShape(23.dp))
                            .background(
                                when {
                                    focused -> Color.White
                                    st.touch && primary -> Color.White
                                    else -> Color.White.copy(alpha = 0.16f)
                                }
                            )
                            .tap { act.stillChoice(i) }.padding(horizontal = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val dark = focused || (st.touch && primary)
                        Text(label, color = if (dark) Color.Black else Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelFrame(title: String, act: OsdActions, wide: Boolean = false, content: @Composable () -> Unit) {
    // See-through: the video stays visible behind the panel (about 75% panel, light dimming).
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).tap(act.closePanels)) {
        Column(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(if (wide) 780.dp else 520.dp)
                .background(Color(0xBF141418)).tap { }
                .padding(horizontal = 32.dp, vertical = 30.dp)
        ) {
            Text(title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            content()
        }
    }
}

/**
 * Audio, Subtitles or Video ([OsdState.trackColumn] 0, 1, 2): one list in a side panel, so long track
 * names fit (on two lines if needed). The three show as tabs at the top: Left/Right or a tap moves
 * between them.
 */
@Composable
private fun TracksPanel(st: OsdState, act: OsdActions) {
    val col = st.trackColumn
    val panels = listOf(Triple("Audio", Glyph.AUDIO, 0), Triple("Subtitles", Glyph.SUBS, 1), Triple("Video", Glyph.VIDEO, 2))
    PanelFrame(panels[col.coerceIn(0, 2)].first, act) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            panels.forEach { (name, glyph, c) ->
                val on = c == col
                Row(
                    Modifier.clip(RoundedCornerShape(16.dp)).background(if (on) Color.White else Color.White.copy(alpha = 0.12f))
                        .tap { act.pickTrack(c, -1) }.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlyphIcon(glyph, if (on) Color.Black else Color.White, 16.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(name, color = if (on) Color.Black else Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        val options = when (col) { 0 -> st.audio + st.audioExtra; 1 -> st.subs; else -> st.playback }
        val list = rememberLazyListState()
        LaunchedEffect(st.trackRow, col) { if (options.isNotEmpty()) list.animateScrollToItem((st.trackRow - 2).coerceAtLeast(0)) }
        LazyColumn(state = list) {
            itemsIndexed(options) { row, o ->
                val focused = st.trackRow == row
                Column {
                    o.section?.let {
                        Text(it, color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 10.dp, top = if (row == 0) 0.dp else 10.dp, bottom = 2.dp))
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(8.dp))
                            .background(if (focused) Color.White else Color.Transparent)
                            .tap { act.pickTrack(col, row) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.width(22.dp)) { if (o.selected) GlyphIcon(Glyph.CHECK, if (focused) Color.Black else Color.White, 16.dp) }
                        // Greyed out: can't be used right now (its line says why).
                        Column(if (o.enabled) Modifier else Modifier.alpha(0.45f)) {
                            Text(o.label, color = if (focused) Color.Black else Color.White, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (o.detail.isNotBlank()) Text(o.detail, color = if (focused) Color.Black.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.55f), fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EpisodesPanel(st: OsdState, act: OsdActions) {
    PanelFrame("Episodes", act) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val canPrev = st.epSeasons.indexOf(st.epSeason) > 0
            val canNext = st.epSeasons.indexOf(st.epSeason) in 0 until st.epSeasons.lastIndex
            Box(Modifier.size(32.dp).tap { act.season(-1) }, contentAlignment = Alignment.Center) {
                if (canPrev) Text("‹", color = Color.White, fontSize = 26.sp)
            }
            Text("Season ${st.epSeason}", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Box(Modifier.size(32.dp).tap { act.season(1) }, contentAlignment = Alignment.Center) {
                if (canNext) Text("›", color = Color.White, fontSize = 26.sp)
            }
        }
        Spacer(Modifier.height(10.dp))
        val list = rememberLazyListState()
        LaunchedEffect(st.epIndex, st.epList) { if (st.epList.isNotEmpty()) list.animateScrollToItem((st.epIndex - 1).coerceAtLeast(0)) }
        LazyColumn(state = list) {
            itemsIndexed(st.epList) { i, ep ->
                val focused = st.epIndex == i
                val current = st.epCurrent?.let { it.season == ep.season && it.number == ep.number } == true
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (focused) Color.White else Color.White.copy(alpha = 0.05f))
                        .tap { act.pickEpisode(i) }
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AsyncImage(
                        Tmdb.img(ep.stillPath, "w300"), null, contentScale = ContentScale.Crop,
                        modifier = Modifier.width(120.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)).background(Color.White.copy(alpha = 0.08f)),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        val fg = if (focused) Color.Black else Color.White
                        Text("${ep.number}. ${ep.name}", color = fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val sub = listOfNotNull(
                            if (current) "Now playing" else null,
                            ep.runtime.takeIf { it > 0 }?.let { "${it}m" },
                        ).joinToString("  ·  ")
                        if (sub.isNotBlank()) Text(sub, color = fg.copy(alpha = 0.65f), fontSize = 13.sp)
                        if (ep.overview.isNotBlank()) Text(ep.overview, color = fg.copy(alpha = 0.65f), fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun SourcesPanel(st: OsdState, act: OsdActions) {
    PanelFrame("Sources", act, wide = true) {
        Text("Pick another source; it carries on from where you are.", color = Color.White.copy(alpha = 0.6f), fontSize = 14.sp)
        Spacer(Modifier.height(10.dp))
        val list = rememberLazyListState()
        LaunchedEffect(st.srcIndex, st.srcList) { if (st.srcList.isNotEmpty()) list.animateScrollToItem((st.srcIndex - 2).coerceAtLeast(0)) }
        LazyColumn(state = list) {
            itemsIndexed(st.srcList) { i, o ->
                val focused = st.srcIndex == i
                val fg = if (focused) Color.Black else Color.White
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (focused) Color.White else Color.White.copy(alpha = if (o.current) 0.12f else 0.05f))
                        .tap { act.pickSource(i) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(o.title, color = fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(o.detail, color = fg.copy(alpha = 0.65f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    when {
                        st.srcBusy == i -> Text("Loading…", color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        o.current -> Text("Playing", color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SubsPanel(st: OsdState, act: OsdActions) {
    PanelFrame("Search Subtitles", act, wide = true) {
        Text("From OpenSubtitles. Your languages come first, then ones made for this exact file.", color = Color.White.copy(alpha = 0.6f), fontSize = 14.sp)
        Spacer(Modifier.height(10.dp))
        st.subsStatus?.let {
            Text(it, color = Color.White, fontSize = 16.sp)
            Spacer(Modifier.height(10.dp))
        }
        val list = rememberLazyListState()
        LaunchedEffect(st.subsIndex, st.subsList) { if (st.subsList.isNotEmpty()) list.animateScrollToItem((st.subsIndex - 2).coerceAtLeast(0)) }
        LazyColumn(state = list) {
            itemsIndexed(st.subsList) { i, o ->
                val focused = st.subsIndex == i
                val fg = if (focused) Color.Black else Color.White
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (focused) Color.White else Color.White.copy(alpha = if (o.current) 0.12f else 0.05f))
                        .tap { act.pickSub(i) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(o.title, color = fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(o.detail, color = fg.copy(alpha = 0.65f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    when {
                        st.subsBusy == i -> Text("Loading…", color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        o.current -> Text("On", color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoPanel(st: OsdState, act: OsdActions) {
    PanelFrame("Playback Info", act, wide = true) {
        // Headings are rows with no label.
        val rows: List<Pair<String?, String>> = st.info.flatMap { s -> listOf<Pair<String?, String>>(Pair(null, s.title)) + s.rows.map { (k, v) -> Pair<String?, String>(k, v) } }
        val list = rememberLazyListState()
        LaunchedEffect(st.infoRow) { list.animateScrollToItem(st.infoRow.coerceIn(0, (rows.size - 1).coerceAtLeast(0))) }
        LazyColumn(state = list) {
            itemsIndexed(rows) { i, (k, v) ->
                if (k == null) {
                    Text(v, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = if (i == 0) 0.dp else 14.dp, bottom = 4.dp))
                } else Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(k, color = Color.White.copy(alpha = 0.55f), fontSize = 14.sp, modifier = Modifier.width(190.dp))
                    Text(v, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun Spinner() {
    val t = rememberInfiniteTransition(label = "spin")
    val angle by t.animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(tween<Float>(900, easing = LinearEasing)),
        label = "angle",
    )
    Canvas(Modifier.size(56.dp)) {
        drawArc(Color.White.copy(alpha = 0.2f), 0f, 360f, false, style = Stroke(5.dp.toPx()))
        drawArc(Color.White, angle, 90f, false, style = Stroke(5.dp.toPx(), cap = StrokeCap.Round))
    }
}

enum class Glyph { PLAY, PAUSE, BACK30, FWD30, EPISODES, SOURCES, SUBS, NEXT, CHECK, BACK, INFO, AUDIO, VIDEO, CAST }

private val ICON_ONLY = setOf(OsdButton.PLAY, OsdButton.AUDIO, OsdButton.SUBS, OsdButton.VIDEO, OsdButton.INFO)

/** Small hand-drawn icons (the app only bundles the core icon set). */
@Composable
fun GlyphIcon(g: Glyph, color: Color, size: androidx.compose.ui.unit.Dp) {
    Canvas(Modifier.size(size)) { drawGlyph(g, color) }
}

private fun DrawScope.drawGlyph(g: Glyph, c: Color) {
    val w = size.width
    val h = size.height
    val stroke = Stroke(w * 0.09f, cap = StrokeCap.Round)
    when (g) {
        Glyph.PLAY -> drawPath(Path().apply { moveTo(w * 0.25f, h * 0.15f); lineTo(w * 0.85f, h * 0.5f); lineTo(w * 0.25f, h * 0.85f); close() }, c)
        Glyph.PAUSE -> {
            drawRoundRect(c, Offset(w * 0.22f, h * 0.15f), Size(w * 0.2f, h * 0.7f), androidx.compose.ui.geometry.CornerRadius(w * 0.04f))
            drawRoundRect(c, Offset(w * 0.58f, h * 0.15f), Size(w * 0.2f, h * 0.7f), androidx.compose.ui.geometry.CornerRadius(w * 0.04f))
        }
        Glyph.BACK30, Glyph.FWD30 -> {
            val fwd = g == Glyph.FWD30
            drawArc(c, if (fwd) -60f else -120f, if (fwd) 300f else -300f, false, Offset(w * 0.12f, h * 0.12f), Size(w * 0.76f, h * 0.76f), style = stroke)
            // arrow head at the top
            val tipX = if (fwd) w * 0.7f else w * 0.3f
            val dir = if (fwd) 1f else -1f
            drawPath(Path().apply {
                moveTo(tipX + dir * w * 0.14f, h * 0.17f); lineTo(tipX - dir * w * 0.04f, h * 0.02f); lineTo(tipX - dir * w * 0.04f, h * 0.32f); close()
            }, c)
            // "30": a 3 as two stacked bumps, then a ring
            val thin = Stroke(w * 0.065f, cap = StrokeCap.Round)
            drawArc(c, -160f, 250f, false, Offset(w * 0.29f, h * 0.38f), Size(w * 0.15f, h * 0.13f), style = thin)
            drawArc(c, -90f, 250f, false, Offset(w * 0.29f, h * 0.51f), Size(w * 0.15f, h * 0.13f), style = thin)
            drawOval(c, Offset(w * 0.5f, h * 0.38f), Size(w * 0.15f, h * 0.26f), style = thin)
        }
        Glyph.EPISODES -> {
            drawRoundRect(c, Offset(w * 0.12f, h * 0.3f), Size(w * 0.66f, h * 0.52f), androidx.compose.ui.geometry.CornerRadius(w * 0.06f), style = stroke)
            drawLine(c, Offset(w * 0.24f, h * 0.18f), Offset(w * 0.88f, h * 0.18f), w * 0.08f, StrokeCap.Round)
            drawLine(c, Offset(w * 0.88f, h * 0.18f), Offset(w * 0.88f, h * 0.68f), w * 0.08f, StrokeCap.Round)
        }
        Glyph.SOURCES -> {
            // A list: three rows, each a dot and a line.
            for (i in 0..2) {
                val y = h * (0.25f + i * 0.25f)
                drawCircle(c, w * 0.06f, Offset(w * 0.18f, y))
                drawLine(c, Offset(w * 0.34f, y), Offset(w * 0.86f, y), w * 0.08f, StrokeCap.Round)
            }
        }
        Glyph.SUBS -> {
            drawRoundRect(c, Offset(w * 0.1f, h * 0.2f), Size(w * 0.8f, h * 0.6f), androidx.compose.ui.geometry.CornerRadius(w * 0.08f), style = stroke)
            drawLine(c, Offset(w * 0.25f, h * 0.5f), Offset(w * 0.45f, h * 0.5f), w * 0.08f, StrokeCap.Round)
            drawLine(c, Offset(w * 0.55f, h * 0.5f), Offset(w * 0.75f, h * 0.5f), w * 0.08f, StrokeCap.Round)
            drawLine(c, Offset(w * 0.25f, h * 0.65f), Offset(w * 0.62f, h * 0.65f), w * 0.08f, StrokeCap.Round)
        }
        Glyph.NEXT -> {
            drawPath(Path().apply { moveTo(w * 0.18f, h * 0.18f); lineTo(w * 0.68f, h * 0.5f); lineTo(w * 0.18f, h * 0.82f); close() }, c)
            drawRoundRect(c, Offset(w * 0.7f, h * 0.18f), Size(w * 0.13f, h * 0.64f), androidx.compose.ui.geometry.CornerRadius(w * 0.03f))
        }
        Glyph.AUDIO -> {
            // A speaker with two sound waves.
            drawPath(Path().apply {
                moveTo(w * 0.12f, h * 0.38f); lineTo(w * 0.28f, h * 0.38f); lineTo(w * 0.48f, h * 0.2f)
                lineTo(w * 0.48f, h * 0.8f); lineTo(w * 0.28f, h * 0.62f); lineTo(w * 0.12f, h * 0.62f); close()
            }, c)
            drawArc(c, -45f, 90f, false, Offset(w * 0.42f, h * 0.32f), Size(w * 0.26f, h * 0.36f), style = stroke)
            drawArc(c, -50f, 100f, false, Offset(w * 0.4f, h * 0.16f), Size(w * 0.48f, h * 0.68f), style = stroke)
        }
        Glyph.VIDEO -> {
            // A picture frame with corner marks (picture size).
            drawRoundRect(c, Offset(w * 0.08f, h * 0.2f), Size(w * 0.84f, h * 0.6f), androidx.compose.ui.geometry.CornerRadius(w * 0.08f), style = stroke)
            val t = w * 0.08f
            drawLine(c, Offset(w * 0.24f, h * 0.36f), Offset(w * 0.38f, h * 0.36f), t, StrokeCap.Round)
            drawLine(c, Offset(w * 0.24f, h * 0.36f), Offset(w * 0.24f, h * 0.48f), t, StrokeCap.Round)
            drawLine(c, Offset(w * 0.76f, h * 0.64f), Offset(w * 0.62f, h * 0.64f), t, StrokeCap.Round)
            drawLine(c, Offset(w * 0.76f, h * 0.64f), Offset(w * 0.76f, h * 0.52f), t, StrokeCap.Round)
        }
        Glyph.CAST -> {
            // A screen with the cast waves in its lower-left corner.
            val t = w * 0.085f
            drawPath(Path().apply {
                moveTo(w * 0.1f, h * 0.38f); lineTo(w * 0.1f, h * 0.2f); lineTo(w * 0.9f, h * 0.2f)
                lineTo(w * 0.9f, h * 0.8f); lineTo(w * 0.55f, h * 0.8f)
            }, c, style = Stroke(t, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
            drawCircle(c, w * 0.06f, Offset(w * 0.12f, h * 0.78f))
            drawArc(c, -90f, 90f, false, Offset(w * 0.12f - w * 0.2f, h * 0.78f - w * 0.2f), Size(w * 0.4f, w * 0.4f), style = Stroke(t, cap = StrokeCap.Round))
            drawArc(c, -90f, 90f, false, Offset(w * 0.12f - w * 0.36f, h * 0.78f - w * 0.36f), Size(w * 0.72f, w * 0.72f), style = Stroke(t, cap = StrokeCap.Round))
        }
        Glyph.INFO -> {
            drawCircle(c, w * 0.4f, Offset(w * 0.5f, h * 0.5f), style = stroke)
            drawCircle(c, w * 0.065f, Offset(w * 0.5f, h * 0.3f))
            drawLine(c, Offset(w * 0.5f, h * 0.45f), Offset(w * 0.5f, h * 0.72f), w * 0.1f, StrokeCap.Round)
        }
        Glyph.CHECK -> drawPath(Path().apply { moveTo(w * 0.15f, h * 0.52f); lineTo(w * 0.4f, h * 0.76f); lineTo(w * 0.86f, h * 0.24f) }, c, style = Stroke(w * 0.14f, cap = StrokeCap.Round))
        Glyph.BACK -> {
            drawLine(c, Offset(w * 0.2f, h * 0.5f), Offset(w * 0.85f, h * 0.5f), w * 0.1f, StrokeCap.Round)
            drawPath(Path().apply { moveTo(w * 0.48f, h * 0.18f); lineTo(w * 0.18f, h * 0.5f); lineTo(w * 0.48f, h * 0.82f) }, c, style = Stroke(w * 0.1f, cap = StrokeCap.Round))
        }
    }
}

/** The age rating in a small outlined badge, then each warning ("Violence · Severe"), beside a thin accent line. */
@Composable
private fun ContentGuideBox(g: ContentGuide) {
    Row(Modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min)) {
        Box(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(com.adamsbuilds.valflix.ui.VF.Accent))
        Spacer(Modifier.width(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (g.rating.isNotBlank()) {
                Text(
                    g.rating, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.border(1.5.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(4.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            g.lines.forEach { (what, how) ->
                Row {
                    Text(what, color = Color.White.copy(alpha = 0.92f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text("  ·  $how", color = Color.White.copy(alpha = 0.6f), fontSize = 15.sp)
                }
            }
        }
    }
}
