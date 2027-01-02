package com.adamsbuilds.valflix.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.adamsbuilds.valflix.accounts.DeviceLinkable
import com.adamsbuilds.valflix.accounts.KeyLinkable
import com.adamsbuilds.valflix.debrid.DebridService
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.player.PlayRequest
import com.adamsbuilds.valflix.player.Playback
import com.adamsbuilds.valflix.player.PlaybackEvents
import com.adamsbuilds.valflix.player.PlaybackSession
import com.adamsbuilds.valflix.player.ImdbLookup
import com.adamsbuilds.valflix.player.scrapeQueryFor
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.DisposableEffect
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.ScrapeResult
import com.adamsbuilds.valflix.scrape.ScrapeStatus
import com.adamsbuilds.valflix.scrape.Source
import com.adamsbuilds.valflix.scrape.SourceKind
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch


/** How many sources autoplay tries in a row before it stops and leaves the list to you. */
private const val AUTOPLAY_TRIES = 5
/** Packs Autoplay opens just to see the episode's own size, at most, before going on. */
private const val SIZE_CHECKS = 4

@Composable
fun SourcesScreen(
    details: Details, episode: Episode?, startOver: Boolean = false, resumePercent: Float? = null,
    autoStart: Boolean = false, choose: Boolean = false, everything: Boolean = false, playCloud: String? = null,
) {
    val nav = LocalNav.current
    val context = LocalContext.current
    val graph = context.graph
    val l = LocalLayout.current
    val scope = rememberCoroutineScope()
    val item = details.item
    val engine = graph.sources
    val statuses by engine.scrapers.status.collectAsState()

    // No IMDb id from TMDb: it's looked for elsewhere first (TMDb again, Trakt, Simkl), then by name.
    var query by remember(details, episode) {
        mutableStateOf(if (details.imdbId != null || ImdbLookup.known(details) != null) scrapeQueryFor(details, episode) else null)
    }
    LaunchedEffect(details, episode) {
        if (query == null) query = scrapeQueryFor(details, episode, ImdbLookup.find(graph, details))
    }
    val audioKinds = details.isAnime && graph.prefs.animeAudio.isNotBlank()
    var result by remember { mutableStateOf<ScrapeResult?>(null) }
    var resolving by remember { mutableStateOf<Source?>(null) }
    var resolveJob by remember { mutableStateOf<Job?>(null) }
    var askFor by remember { mutableStateOf<PlayRequest?>(null) }
    // An uncached torrent of several movies was picked: asked about before it's sent to download.
    var askCollection by remember { mutableStateOf<Pair<Source, List<Source>?>?>(null) }
    var autoplayed by remember { mutableStateOf(false) }
    // Autoplay ran out of cloud files while the scrapers were still searching: it carries on once they're in.
    var autoplayWaiting by remember { mutableStateOf(false) }
    // Wait for a better match: your own copies are in, but none is just what you prefer, so every source is checked first.
    var wantsBetter by remember { mutableStateOf(false) }
    // Rows that couldn't play, by Source.key (one torrent can be a row per debrid).
    val failed = remember { mutableStateListOf<String>() }
    // The list a source was picked from (All, or a debrid / scraper filter): if it fails, the next
    // row of that list is tried, and the player's Change source offers that list.
    var pickedFrom by remember { mutableStateOf<List<Source>?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var linkTarget by remember { mutableStateOf<DebridService?>(null) }
    // A row's hold-OK menu: the row and the list it's in.
    var sourceMenu by remember { mutableStateOf<Pair<Source, List<Source>>?>(null) }
    val firstFocus = remember { FocusRequester() }

    val subtitle = episode?.let { "S${it.season} E${it.number}  ·  ${it.name}" } ?: item.year
    val meta = listOf(item.type.path, item.id.toString(), item.title, item.backdropPath ?: "", item.posterPath ?: "").joinToString("|")

    // Autoplay run: which source in the list is being tried, and the link handed to the player.
    var autoIndex by remember { mutableIntStateOf(-1) }
    var autoTotal by remember { mutableIntStateOf(0) }
    // Sources autoplay tried that didn't play: after 5 it stops and leaves the list to you (a long run
    // of failures usually means a debrid is refusing everything, and every try costs it requests).
    var autoFailures by remember { mutableIntStateOf(0) }
    // Copies passed over for a better one (not failures: they'd play).
    var passes by remember { mutableIntStateOf(0) }
    var autoLaunchedUrl by remember { mutableStateOf<String?>(null) }
    var autoLaunchedHash by remember { mutableStateOf<String?>(null) }
    // The playing source was started for you (Autoplay / Resume with the same source), not picked from the list.
    var startedAutomatically by remember { mutableStateOf(false) }
    // Resume with the same source: which source was played last for this movie / episode.
    val rememberKey = "lastsrc.${item.type.path}.${item.id}" + (episode?.let { ".${it.season}.${it.number}" } ?: "")
    // Partway through it, that source is asked for straight away, while the search runs behind it.
    val resumeFrom = remember(details, episode) {
        val saved = com.adamsbuilds.valflix.scrape.SavedSource.read(graph.prefs.str(rememberKey))
        val here = graph.prefs.allProgress().firstOrNull { it.key == graph.prefs.progressKey(item.id, episode?.season, episode?.number) }
        val partway = resumePercent != null || here != null && com.adamsbuilds.valflix.scrape.SavedSource.partway(here.positionMs, here.durationMs)
        saved?.takeIf { graph.prefs.rememberSource && !choose && !everything && playCloud == null && !startOver && partway && engine.canResume(it) }
    }
    var resumeTried by remember { mutableStateOf(false) }
    /** The player has the link made before the search was done. */
    var resumeLaunched by remember { mutableStateOf(false) }
    /** ValFlix's own player was opened from here and hasn't come back yet. */
    var playerOpened by remember { mutableStateOf(false) }
    // Loading page: covers this screen while Autoplay works, and goes the moment you'd need the list
    // (nothing fits, nothing plays, autoplay gives up, OK pressed on it, or you're back from a film).
    var tvStatic by remember {
        mutableStateOf(((graph.prefs.autoplay && !choose) || autoStart || resumeFrom != null) && playCloud == null)
    }

    // Since when this page has been open: what's played from it is where the next copy picked carries on.
    val opened = remember(details, episode) { System.currentTimeMillis() }

    fun rememberPlayed(src: Source) = graph.prefs.set(rememberKey, com.adamsbuilds.valflix.scrape.SavedSource.write(src))
    fun remembered(all: List<Source>): Source? {
        val saved = com.adamsbuilds.valflix.scrape.SavedSource.read(graph.prefs.str(rememberKey)) ?: return null
        val hash = saved.key; val name = saved.name
        // One that just failed isn't tried again.
        val list = all.filter { it.key !in failed }
        // Saved as the row's key (hash, or hash@debrid when it was pinned): the same row if it's
        // there, else the same torrent, else the same name.
        return list.firstOrNull { hash.isNotBlank() && it.key.equals(hash, true) }
            ?: list.firstOrNull { hash.isNotBlank() && it.hash.equals(hash.substringBefore('@'), true) }
            ?: list.firstOrNull { it.name == name }
    }

    fun startPlayer(url: String, auto: Boolean = false, src: Source? = null, canPass: Boolean = false) {
        PlaybackEvents.lastFailedUrl = null
        PlaybackEvents.passedUrl = null
        PlaybackSession.canPass = canPass
        PlaybackSession.wantsList = false
        val with = com.adamsbuilds.valflix.player.PlayerApps.chosen(context, graph.prefs)
        playerOpened = auto || with != com.adamsbuilds.valflix.player.PlayWith.Ask
        // What the player's Sources button offers: everything here that plays right away.
        PlaybackSession.sources = (pickedFrom ?: result?.sources).orEmpty().filter { (it.isDirect || it.cachedOn.isNotEmpty()) && it.key !in failed }
        PlaybackSession.query = query
        PlaybackSession.debridNames = result?.debridNames.orEmpty()
        PlaybackSession.playingHash = src?.key
        PlaybackSession.rememberKey = rememberKey
        PlaybackSession.closedByBack = false
        PlaybackSession.auto = startedAutomatically && ((graph.prefs.autoplay && !choose) || autoStart)
        // The resume point this page was opened with is old once something's been played from it.
        val spot = PlaybackSession.spot?.takeIf { it.carriesOn(graph.prefs.progressKey(item.id, episode?.season, episode?.number), opened, startOver) }
        val req = PlayRequest(
            url, item.title, subtitle, item.type, item.id, episode?.season, episode?.number, meta,
            autoplay = auto, startOver = startOver && spot == null, resumePercent = resumePercent, resumeMs = spot?.pos,
        )
        PlaybackSession.pending = null
        PlaybackSession.start(graph, details, episode)
        when (with) {
            is com.adamsbuilds.valflix.player.PlayWith.App -> Playback.other(context, req, with.app)
            com.adamsbuilds.valflix.player.PlayWith.Ask -> if (auto) Playback.builtIn(context, req) else askFor = req
            com.adamsbuilds.valflix.player.PlayWith.ValFlix -> Playback.builtIn(context, req)
        }
    }

    fun autoplayGivesUp(): Boolean {
        if (autoFailures < AUTOPLAY_TRIES) return false
        resolving = null
        autoIndex = -1
        com.adamsbuilds.valflix.core.AppLog.w("resolve", "autoplay: $autoFailures sources in a row didn't play, stopping (pick one from the list)")
        tvStatic = false
        Toast.makeText(context, "$autoFailures sources in a row wouldn't play, so pick one from the list.", Toast.LENGTH_LONG).show()
        return true
    }

    /**
     * Autoplay: tries sources in order without any error pop-ups, skipping ones that won't
     * resolve, until one is handed to the player. If the player then can't start it, the
     * player comes straight back and the run carries on from the next source. After
     * [AUTOPLAY_TRIES] failures it stops and shows the list.
     */
    fun runAutoplay(from: Int) {
        val q = query ?: return
        // (With exact sizes learned since the search, from checking a pack's episode.)
        val playable = result?.sources?.filter { (it.isDirect || it.cachedOn.isNotEmpty()) && it.key !in failed }.orEmpty().map { engine.withSizes(it, q) }
            // Still searching: your servers' files only when they go first anyway. Otherwise they wait to be compared with the rest.
            .filter { result?.partial != true || graph.prefs.serversFirst || it.server == null }
        // Autoplay's own limits (quality, size); the list keeps everything else.
        // One that might be another show isn't played by itself while there are sure ones.
        val sure = playable.any { !it.isDirect && it.sureTitle }
        val searching = result?.partial == true
        val candidates = engine.autoplayOrder(playable, q, searching)
        val held = if (searching && candidates.isEmpty() && graph.prefs.autoplayWaitBetter) playable.filter { engine.fitsAutoplay(it, q) } else emptyList()
        if (held.isNotEmpty() && !wantsBetter) com.adamsbuilds.valflix.core.AppLog.i("resolve",
            "autoplay: your own copies aren't just what you prefer (${held.first().name.take(70)}, ${held.first().quality}), checking every source first")
        else if (searching && candidates.isEmpty()) playable.firstOrNull { it.server != null }?.let {
            com.adamsbuilds.valflix.core.AppLog.i("resolve", "autoplay: your own copy is outside the Autoplay limits (${it.name.take(70)}, ${it.quality}, ${"%.1f".format(java.util.Locale.US, it.sizeGb)} GB), so the other sources are next")
        }
        wantsBetter = held.isNotEmpty() || wantsBetter && searching
        if (candidates.isEmpty() && playable.isNotEmpty() && result?.partial != true) {
            autoIndex = -1
            tvStatic = false
            val lowOnly = result?.theaterOnly == true && playable.all { !graph.prefs.qualityEnabled(it.quality) }
            Toast.makeText(
                context,
                if (lowOnly) "It's only in theaters, so there are just CAM, telesync or screener copies. Pick one if you'd like."
                else if (playable.all { engine.wrongColours(it) }) "Every copy is Dolby Vision only, which may show the wrong colors on this TV. Pick one to try it."
                else "Nothing fits your Autoplay limits (quality, size, language, words to avoid), so pick a source.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        pickedFrom = null
        resolveJob?.cancel()
        resolveJob = scope.launch {
            autoTotal = candidates.size
            var checks = 0
            var tooBig = 0
            val failuresBefore = autoFailures
            for (i in from until candidates.size) {
                // An earlier check may have told this one's size too.
                val src = engine.withSizes(candidates[i], q)
                if (!engine.fitsAutoplay(src, q)) { tooBig++; continue }
                // A pack over the limit by a size that may be the whole pack's: the episode's own decides, before it plays.
                // A few at most, since each takes a moment.
                val max = engine.sizeToCheck(src, q)
                if (max > 0 && ++checks > SIZE_CHECKS) { tooBig++; continue }
                autoIndex = i
                resolving = src
                val r = engine.resolve(if (max > 0) src.copy(maxGb = max) else src, q)
                if (r == null && max > 0 && com.adamsbuilds.valflix.debrid.FilePick.overLimit) { tooBig++; continue }
                if (r == null) {
                    // A server that says why (Plex's pass for watching away from home, a missing file): shown, or it'd just skip on.
                    if (src.server != null) graph.servers.lastRefusal?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                    failed += src.key
                    autoFailures++
                    if (autoplayGivesUp()) return@launch
                    continue
                }
                resolving = null
                autoLaunchedUrl = r.first
                autoLaunchedHash = src.key
                rememberPlayed(src)
                PlaybackEvents.lastFailedUrl = null
                startedAutomatically = true
                // Says where it came from: your cloud's copies go first, whatever else was found.
                src.cloud?.let { c ->
                    Toast.makeText(context, "Playing from your ${engine.linkedDebrids().firstOrNull { it.id == c.service }?.name ?: "debrid"} cloud", Toast.LENGTH_SHORT).show()
                }
                // Or why your cloud's copy isn't the one playing.
                val inCloud = playable.filter { it.cloud != null }
                if (src.cloud == null && inCloud.isNotEmpty() && inCloud.all { engine.overAutoplayLimit(it, q) }) {
                    com.adamsbuilds.valflix.core.AppLog.i("resolve", "autoplay: your cloud's copy is over the limits: " + inCloud.take(3).joinToString(" · ") { "${it.name.take(60)} (${it.quality}, ${"%.2f".format(it.sizeGb)} GB)" })
                    Toast.makeText(context, if (inCloud.size == 1) "Your cloud copy is over your Autoplay limit" else "Your cloud copies are over your Autoplay limit", Toast.LENGTH_LONG).show()
                }
                // One already at the back of the line plays as it is: there's nothing better.
                val canPass = passes < com.adamsbuilds.valflix.scrape.PassOver.MOST && engine.leftForLast(q)(src) == 0 && (i < candidates.lastIndex || result?.partial == true)
                startPlayer(r.first, auto = true, src = src, canPass = canPass)
                return@launch
            }
            resolving = null
            autoIndex = -1
            // Only your cloud was in so far: try the scrapers' sources when they arrive (or now, if they're in).
            if (result?.partial == true) { autoplayWaiting = true; return@launch }
            val more = result?.sources?.map { engine.withSizes(it, q) }?.filter { (it.isDirect || it.cachedOn.isNotEmpty()) && it.key !in failed && engine.fitsAutoplay(it, q) && (!sure || it.sureTitle) }.orEmpty()
            if (more.any { m -> candidates.none { it.key == m.key } }) { runAutoplay(0); return@launch }
            tvStatic = false
            Toast.makeText(
                context,
                if (tooBig > 0 && autoFailures == failuresBefore) "Nothing fits your Autoplay limits (quality, size, language, words to avoid), so pick a source."
                else "None of the sources would play. Pick one from the list to see what's wrong.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /**
     * Plays the row you picked. If its debrid can't serve it after all, the row is dropped and the
     * next one of the same list is tried (a debrid filter's list stays on that debrid).
     */
    fun play(source: Source, automatic: Boolean = false, list: List<Source>? = null, downloadAll: Boolean = false) {
        val q = query ?: return
        if (source.pack == com.adamsbuilds.valflix.scrape.Collections.PACK && !source.isDirect && source.cachedOn.isEmpty() && !downloadAll) {
            if (!automatic) askCollection = source to list
            return
        }
        startedAutomatically = automatic
        // Anything you pick counts as the start: once the search finishes, Resume with the same source and Autoplay
        // don't start a second player on top. (Picking a cloud file while the search ran did exactly that:
        // the remembered copy of the same file opened over it, and leaving the second player uncovered the
        // first one, still paused, whose stop saved an old progress point over the finished movie.)
        autoplayed = true
        autoplayWaiting = false
        resolveJob?.cancel()
        autoIndex = -1
        autoLaunchedUrl = null
        pickedFrom = list
        resolveJob = scope.launch {
            var src = source
            while (true) {
                resolving = src
                val r = engine.resolve(src, q, allowUncached = (downloadAll && src.key == source.key) || result?.hidden?.any { it.hash == src.hash } == true)
                resolving = null
                if (r != null) {
                    rememberPlayed(src)
                    startPlayer(r.first, src = src)
                    return@launch
                }
                // Your own server wouldn't send it: said, and the list is yours again. It stays there to try later, and nothing
                // else is played in its place.
                if (src.server != null) {
                    tvStatic = false
                    Toast.makeText(context, graph.servers.lastRefusal ?: "${src.provider} wouldn't send that one. Try it again, or pick another.", Toast.LENGTH_LONG).show()
                    return@launch
                }
                // The debrid said cached but couldn't serve it: drop it so it isn't picked again.
                // (Easynews often has it a minute later, so it stays in the list.)
                val easynews = src.kind == SourceKind.EASYNEWS
                if (!easynews) failed += src.key
                val who = if (easynews) "Easynews" else (src.pinned?.let { setOf(it) } ?: src.cachedOn).mapNotNull { result?.debridNames?.get(it) }.joinToString(" / ").ifBlank { "Your debrid" }
                val from = list.orEmpty()
                val next = from.drop(from.indexOfFirst { it.key == src.key } + 1)
                    .firstOrNull { it.key != src.key && it.key !in failed && (it.isDirect || it.cachedOn.isNotEmpty()) }
                if (list == null || next == null) {
                    tvStatic = false
                    Toast.makeText(
                        context,
                        if (easynews) "Easynews isn't sending that file right now. Try it again in a minute, or pick another."
                        else "$who couldn't play that one after all, so it's been removed. Try the next source.",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                Toast.makeText(
                    context,
                    if (easynews) "Easynews isn't sending that file right now, so the next one is being tried." else "$who couldn't play that one, so the next one is being tried.",
                    Toast.LENGTH_LONG,
                ).show()
                src = next
            }
        }
    }

    /** The search is in: carry on with Autoplay, or play last time's source, or show the list. */
    fun afterSearch(r: ScrapeResult) {
        if (autoplayWaiting) {
            autoplayWaiting = false
            runAutoplay(0)
            return
        }
        // Resume with the same source: the one played last time goes straight to the player when it's found again.
        if (graph.prefs.rememberSource && !choose && !autoplayed) {
            // (Not a copy whose colors come out wrong on this TV.)
            val again = (remembered(r.sources) ?: remembered(r.hidden))?.takeIf { !engine.wrongColours(it) }
            if (again != null) {
                autoplayed = true
                play(again, automatic = true)
                return
            }
        }
        // "Choose source" always shows the list, even with Autoplay on.
        if (((graph.prefs.autoplay && !choose) || autoStart) && !autoplayed && r.sources.any { it.isDirect || it.cachedOn.isNotEmpty() }) {
            autoplayed = true
            runAutoplay(0)
        }
        // The search is done and nothing was started (nothing playable found): the list is needed.
        if (!autoplayed) tvStatic = false
    }

    // Back from the player: if it couldn't start the autoplayed link, try the next source.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event != Lifecycle.Event.ON_RESUME) return@LifecycleEventObserver
            // The player asked for another episode (Next episode / Episodes): play that one.
            PlaybackSession.pending?.let { ep ->
                PlaybackSession.pending = null
                autoLaunchedUrl = null
                if (item.type == MediaType.TV) {
                    nav.replace(Screen.Sources(details, ep, autoStart = true))
                    return@LifecycleEventObserver
                }
            }
            // Autoplay (or Resume with the same source) picked the source and you pressed Back in the player: you
            // never chose from this list, so Back goes on past it, to the page you came from.
            // Failures still come back here; so does Back after you picked a source yourself.
            if (PlaybackSession.closedByBack) {
                PlaybackSession.closedByBack = false
                if (startedAutomatically) {
                    resolveJob?.cancel()
                    autoLaunchedUrl = null
                    nav.back()
                    return@LifecycleEventObserver
                }
            }
            // The player went some other way (ValFlix was opened again from outside while it was in the background):
            // the same, you're not left on a list you never opened. If something failed, or you asked for it, the list is what you need.
            val opened = playerOpened
            playerOpened = false
            if (opened && startedAutomatically && PlaybackEvents.lastFailedUrl == null && !PlaybackSession.wantsList) {
                resolveJob?.cancel()
                autoLaunchedUrl = null
                nav.back()
                return@LifecycleEventObserver
            }
            val launched = autoLaunchedUrl ?: return@LifecycleEventObserver
            autoLaunchedUrl = null
            val resumed = resumeLaunched
            resumeLaunched = false
            if (PlaybackEvents.passedUrl == launched) {
                // It goes to the back of the line, and the next one plays.
                PlaybackEvents.passedUrl = null
                passes++
                runAutoplay(0)
                return@LifecycleEventObserver
            }
            if (PlaybackEvents.lastFailedUrl == launched && PlaybackEvents.lastStartedUrl != launched) {
                autoLaunchedHash?.let { failed += it }
                if (resumed) {
                    // Last time's source wouldn't start: on as if it hadn't been tried (now, or once the search is in).
                    autoplayed = false
                    result?.takeIf { !it.partial }?.let { afterSearch(it) }
                    return@LifecycleEventObserver
                }
                autoFailures++
                if (!autoplayGivesUp()) runAutoplay(0)
            } else {
                autoIndex = -1
                autoFailures = 0
                tvStatic = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(query, reload) {
        val query = query ?: return@LaunchedEffect
        result = null
        val wantsAutoplay = (graph.prefs.autoplay && !choose) || autoStart
        // Last time's source, at the same time as the search: it plays as soon as its link is there, and if it
        // doesn't work out the search has a head start.
        if (resumeFrom != null && !resumeTried && !autoplayed) {
            resumeTried = true
            autoplayed = true
            resolveJob = scope.launch {
                val (link, bad) = engine.resume(resumeFrom, query)
                if (link != null) {
                    autoLaunchedUrl = link
                    autoLaunchedHash = resumeFrom.key
                    PlaybackEvents.lastFailedUrl = null
                    startedAutomatically = true
                    resumeLaunched = true
                    startPlayer(link, auto = com.adamsbuilds.valflix.player.PlayerApps.chosen(context, graph.prefs) != com.adamsbuilds.valflix.player.PlayWith.Ask, src = resumeFrom.source)
                    return@launch
                }
                if (bad) failed += resumeFrom.key
                autoplayed = false
                result?.takeIf { !it.partial }?.let { afterSearch(it) }
            }
        }
        // Your debrid cloud's files and your own servers' show as soon as they're found, at the top and playable
        // while the add-ons search. (They used to wait for the slowest add-on and the debrid check after it.)
        val started = System.currentTimeMillis()
        // Sources for the next episode may already have been looked up while the last one played.
        val pre = if (everything) null else PlaybackSession.takePrefetched(query)
        val ahead = kotlinx.coroutines.flow.MutableStateFlow(emptyList<Source>() to false)
        val finding = async { pre?.let { runCatching { it.await() }.getOrNull() } ?: engine.find(query, everything) { list, all -> ahead.value = list to all } }
        val inCloud = async { if (everything) emptyList<Source>() to null else engine.findCloud(query) }
        var cloud = emptyList<Source>()
        var cloudIn = false
        var serversIn = false
        var serversTried = false
        // The source played last time, when it's to be used again, may be one that's still being searched for.
        val waitsForLast = graph.prefs.rememberSource && !choose && com.adamsbuilds.valflix.scrape.SavedSource.read(graph.prefs.str(rememberKey)) != null
        fun soFar() {
            val servers = ahead.value.first
            val list = cloud + servers
            if (list.isEmpty()) return
            if (result?.sources != list) {
                if (servers.isNotEmpty() && result?.sources?.any { it.server != null } != true) com.adamsbuilds.valflix.core.AppLog.i("search", "servers' files listed after ${System.currentTimeMillis() - started} ms, still searching")
                result = ScrapeResult(
                    sources = list, totalFound = list.size, linkedDebrids = engine.linkedDebrids().map { it.short },
                    debridNames = graph.debrids.associate { it.id to it.name }, partial = true,
                )
            }
            // The cloud goes first, so nothing starts by itself before it has answered.
            if (!cloudIn) return
            // Play from the ready window: the copy that just finished, whatever the autoplay limits say.
            val ready = playCloud?.let { id -> cloud.firstOrNull { it.cloud?.service == id } }
            val serversNow = serversIn && servers.isNotEmpty() && graph.prefs.serversFirst && !waitsForLast && !serversTried
            if (ready != null && !autoplayed) {
                autoplayed = true
                com.adamsbuilds.valflix.core.AppLog.i("cloud", "ready window: playing ${ready.name.take(80)} from your cloud")
                play(ready)
            } else if (wantsAutoplay && !autoplayed && (cloud.isNotEmpty() || serversNow)) {
                autoplayed = true
                serversTried = serversIn
                runAutoplay(0)
            } else if (autoplayWaiting && serversNow) {
                // Nothing in the cloud would do: your servers' copies next, still ahead of the add-ons'.
                serversTried = true
                autoplayWaiting = false
                runAutoplay(0)
            }
        }
        val watching = launch {
            launch { cloud = inCloud.await().first; cloudIn = true; soFar() }
            // One server that's slow or off doesn't hold up the others for long.
            launch { ahead.first { it.first.isNotEmpty() }; delay(3_000); serversIn = true; soFar() }
            // Autoplay has just run out of cloud files, with the servers' already here.
            launch { androidx.compose.runtime.snapshotFlow { autoplayWaiting }.collect { if (it) soFar() } }
            ahead.collect { if (it.second) serversIn = true; soFar() }
        }
        val found = finding.await()
        cloud = inCloud.await().first
        watching.cancel()
        // A cloud that was slow: its files go in the list when they come.
        inCloud.await().second?.let { late ->
            launch {
                val more = late.await()
                val now = result ?: return@launch
                val new = more.filter { m -> now.sources.none { it.hash == m.hash } }
                if (new.isNotEmpty()) result = now.copy(sources = new + now.sources, totalFound = now.totalFound + new.size)
            }
        }
        val r = if (cloud.isEmpty()) found else found.copy(sources = cloud + found.sources.filter { it.cloud == null }, totalFound = found.totalFound + cloud.size)
        result = r
        // Last time's source is already playing: the player's Sources button gets the list now it's in.
        if (resumeLaunched && PlaybackSession.rememberKey == rememberKey) {
            PlaybackSession.sources = r.sources.filter { (it.isDirect || it.cachedOn.isNotEmpty()) && it.key !in failed }
            PlaybackSession.debridNames = r.debridNames
        }
        // A cloud or server file already playing: the player's Sources button gets the whole list now it's in.
        if (PlaybackSession.rememberKey == rememberKey && PlaybackSession.playingHash?.let { it.startsWith("cloud:") || it.startsWith("server:") } == true) {
            PlaybackSession.sources = r.sources.filter { (it.isDirect || it.cachedOn.isNotEmpty()) && it.key !in failed }
        }
        afterSearch(r)
    }

    // It's taking a while: what it's waiting for.
    val pending by engine.waitingFor.collectAsState()
    val waitOn = if (result?.partial == false && resolving == null) null else waitingLine(
        resolving?.takeIf { it.server == null }?.let { s -> (s.pinned ?: s.cachedOn.firstOrNull())?.let { id -> graph.debrids.firstOrNull { it.id == id }?.name } },
        pending.values.flatten().distinct(), statuses.filter { !it.done }.map { it.provider },
    )
    var waitLine by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(waitOn, wantsBetter) {
        waitLine = if (wantsBetter && result?.partial != false) BETTER else null
        if (waitOn == null) return@LaunchedEffect
        delay(2_000)
        waitLine = if (wantsBetter && result?.partial != false) "$BETTER $waitOn" else waitOn
    }

    // The list is on screen: exact episode and pack sizes for what the search couldn't tell. Same rows, same order.
    val listShown = !tvStatic && result?.partial == false
    LaunchedEffect(query, reload, listShown) {
        val q = query ?: return@LaunchedEffect
        val r = result?.takeIf { listShown } ?: return@LaunchedEffect
        val sized = engine.learnSizes(r.sources, q)
        if (sized != r.sources && result === r) result = r.copy(sources = sized)
    }

    Box(Modifier.fillMaxSize()) {
        BackdropLayer(Tmdb.img(item.backdropPath, "w1280"), dim = 0.55f)
        val left: @Composable () -> Unit = {
            Column(Modifier.width(if (l.isPhone) l.screenW - l.edge * 2 else l.screenW * 0.26f)) {
                if (!l.isPhone) {
                    AsyncImage(
                        Tmdb.img(episode?.stillPath ?: item.backdropPath, "w780"), null, contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(16.dp)),
                    )
                    Spacer(Modifier.height(12.dp))
                }
                Text(item.title, color = VF.Text, fontSize = l.pageTitle * 0.8f, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(subtitle, color = VF.TextDim, fontSize = l.meta, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(18.dp))
                ScrapeStatusList(statuses, result, failed, waitLine)
            }
        }

        // Loading page: only the page, so nothing hidden under it can be pressed (Back still cancels).
        // OK on it stops Autoplay and shows the list.
        if (tvStatic) LoadingPage(Tmdb.img(item.backdropPath, "w1280"), item.title, subtitle.orEmpty(), waiting = waitLine, onChoose = {
            resolveJob?.cancel()
            resolving = null
            autoIndex = -1
            autoplayed = true
            autoplayWaiting = false
            tvStatic = false
            com.adamsbuilds.valflix.core.AppLog.i("resolve", "autoplay: stopped from the loading page, showing the list")
        }) else {
            Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = l.edge, vertical = l.safeV)) {
                if (l.isPhone) {
                    left()
                    Spacer(Modifier.height(16.dp))
                    SourceList(result, failed, query?.imdbId?.isBlank() == true, firstFocus, { s, list -> play(s, list = list) }, { linkTarget = it }, Modifier.fillMaxWidth().weight(1f), audioKinds, onMenu = { s, list -> sourceMenu = s to list })
                } else {
                    Row(Modifier.fillMaxSize()) {
                        left()
                        Spacer(Modifier.width(28.dp))
                        SourceList(result, failed, query?.imdbId?.isBlank() == true, firstFocus, { s, list -> play(s, list = list) }, { linkTarget = it }, Modifier.weight(1f).fillMaxHeight(), audioKinds, onMenu = { s, list -> sourceMenu = s to list })
                    }
                }
            }

            resolving?.let { src ->
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.7f)), contentAlignment = Alignment.Center) {
                    GlassPanel(Modifier.padding(24.dp)) {
                        Column(Modifier.padding(36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Loading(label = when {
                                autoIndex >= 0 -> "Autoplay: trying source ${autoIndex + 1} of $autoTotal…"
                                src.isDirect -> "Opening ${src.provider}…"
                                src.cloud != null -> "Opening it from your " + (result?.debridNames?.get(src.cloud.service) ?: "debrid") + " cloud…"
                                else -> "Getting the link from " + (src.cachedOn.mapNotNull { result?.debridNames?.get(it) }.firstOrNull() ?: "your debrid") + "…"
                            })
                            Spacer(Modifier.height(10.dp))
                            Text(src.name, color = VF.TextFaint, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(420.dp))
                        }
                    }
                }
            }
        }

        linkTarget?.let { d ->
            if (d is DeviceLinkable && d.codeLinking) {
                LinkDialog(d.name, start = { d.startDeviceLink() }, missingSetupHint = null,
                    onLinked = { reload++ }, onDismiss = { linkTarget = null })
            } else if (d is KeyLinkable) {
                InputDialog(
                    title = "Link ${d.name}",
                    help = "Paste your ${d.name} API key. You'll find it at ${d.keyUrl.removePrefix("https://")}",
                    onDismiss = { linkTarget = null },
                    onSubmit = { key -> if (key.isBlank()) "Enter a key first." else d.linkWithKey(key).also { if (it == null) reload++ } },
                )
            }
        }

        sourceMenu?.let { (src, list) ->
            val clouds = engine.cloud.active()
            // Every cloud you use: the ones it's cached on first (straight in), then the others, which
            // download it first. Usenet only goes to TorBox; direct links and your own cloud files can't be added.
            // A source cached on several debrids shows as one row per debrid: what it's cached on is all of them.
            val cachedAll = src.cachedOn + result?.sources.orEmpty().filter { it.hash == src.hash && it.cloud == null }.flatMap { it.cachedOn }
            val targets = when {
                src.cloud != null || src.directUrl != null || src.kind == SourceKind.EASYNEWS -> emptyList()
                src.kind == SourceKind.NZB -> clouds.filter { it.id == "tb" }
                src.hash.isBlank() -> emptyList()
                else -> clouds.sortedBy { if (it.id in cachedAll) 0 else 1 }
            }
            Dialog(onDismissRequest = { sourceMenu = null }) {
                val fr = remember { FocusRequester() }
                GlassPanel(Modifier.background(Color(0xFF1C1C22), RoundedCornerShape(20.dp))) {
                    // The menu opens while OK is still held: swallow that release so it doesn't press Play.
                    Column(Modifier.onPreviewKeyEvent { LongPressGuard.swallow(it) }.padding(28.dp).widthIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(src.name, color = VF.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(6.dp))
                        PillButton("Play", focusRequester = fr, primary = true, onClick = { sourceMenu = null; play(src, list = list) })
                        targets.forEach { d ->
                            val cachedThere = d.id in cachedAll
                            val whole = src.pack == com.adamsbuilds.valflix.scrape.Collections.PACK
                            val label = "Add to ${d.name} cloud" + when {
                                whole && cachedThere -> " (all its movies)"
                                whole -> " (downloads all its movies first)"
                                cachedThere -> ""
                                else -> " (downloads it first)"
                            }
                            PillButton(label, onClick = {
                                sourceMenu = null
                                val q = query
                                scope.launch {
                                    val ok = engine.cloud.keep(d, src.copy(cachedOn = cachedAll), q = q)
                                    Toast.makeText(
                                        context,
                                        if (!ok) cloudRefusal(d)
                                        else if (!cachedThere) "Sent to your ${d.name} cloud. It'll be there once ${d.name} has downloaded it."
                                        else "Added to your ${d.name} cloud",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            })
                        }
                        if (targets.isEmpty() && src.cloud == null && src.server == null && clouds.isEmpty()) Text(
                            "Turn on Scrape debrid cloud (Settings › Sources) to add sources to your cloud.",
                            color = VF.TextFaint, fontSize = 13.sp,
                        )
                        RequestFocusOnce(fr)
                    }
                }
            }
        }

        askCollection?.let { (src, list) ->
            ConfirmDialog(
                "Play from this collection?",
                "It holds several movies and isn't cached, so your debrid may start downloading all of them.",
                "Play anyway",
                onConfirm = { play(src, list = list, downloadAll = true) },
                onDismiss = { askCollection = null },
            )
        }

        askFor?.let { req ->
            val apps = remember { com.adamsbuilds.valflix.player.PlayerApps.installed(context) }
            ChoiceDialog(
                "Play with", listOf(com.adamsbuilds.valflix.player.PlayerApps.OWN to "ValFlix") + apps.map { it.pkg to it.name }, "",
                onPick = { pick ->
                    playerOpened = true
                    val app = apps.firstOrNull { it.pkg == pick }
                    if (app == null) Playback.builtIn(context, req) else Playback.other(context, req, app)
                },
                onDismiss = { askFor = null },
            )
        }
    }
}

/** Nothing can be told to be cached: Hide uncached is on and only services that don't say are linked ([linked]: "RD", "AD"…). */
internal fun cantTellCached(hideUncached: Boolean, linked: List<String>): Boolean = hideUncached && linked.isNotEmpty() && linked.all { it == "RD" || it == "AD" }

private const val BETTER = "Checking for a better copy…"

/** What the search or the source being opened is waiting for; null when nothing is. */
internal fun waitingLine(link: String?, debrids: List<String>, searching: List<String>): String? = when {
    link != null -> "Waiting for $link…"
    searching.isNotEmpty() -> "Waiting for ${com.adamsbuilds.valflix.scrape.Waits.names(searching)}…"
    debrids.isNotEmpty() -> "Waiting for ${com.adamsbuilds.valflix.scrape.Waits.names(debrids)}…"
    else -> null
}

@Composable
private fun ScrapeStatusList(statuses: List<ScrapeStatus>, result: ScrapeResult?, failed: List<String>, waiting: String? = null) {
    val l = LocalLayout.current
    val shown = result?.sources?.filter { it.key !in failed }.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        statuses.forEach { (name, count, done, problem, said) ->
            // "found · shown": duplicates, uncached and over-size results don't make the list.
            val shownHere = if (result == null) null else shown.count { name in it.providers }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (done) Text(if (count > 0) "●" else "○", color = if (count > 0) VF.Cached else VF.TextFaint, fontSize = l.small, modifier = Modifier.width(20.dp))
                else CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(12.dp))
                if (!done) Spacer(Modifier.width(8.dp))
                Text(name, color = VF.TextDim, fontSize = l.small, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(10.dp))
                Text(
                    when {
                        !done -> ""
                        said -> "error"
                        problem != null -> problem
                        shownHere == null || count == 0 -> "$count"
                        else -> "$count · $shownHere shown"
                    },
                    color = VF.TextFaint, fontSize = l.small,
                )
            }
            // The add-on's own message (a wrong key, a limit reached).
            if (said && problem != null) Text(problem, color = VF.TextDim, fontSize = l.small, maxLines = 3, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 20.dp))
        }
        if (waiting != null) Text(waiting, color = VF.TextDim, fontSize = l.small, modifier = Modifier.padding(top = 4.dp))
        if (result != null) {
            Spacer(Modifier.height(6.dp))
            val from = result.checkedLine(shown)?.let { "\n$it" }.orEmpty()
            Text(if (result.partial) "Still searching…" else "${result.totalFound} found · ${result.sources.size} shown$from", color = VF.TextFaint, fontSize = l.small, lineHeight = l.small * 1.4f)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceList(
    result: ScrapeResult?,
    failed: List<String>,
    noImdb: Boolean,
    firstFocus: FocusRequester,
    /** The row picked, and the list it was picked from (what's on screen with the current filter). */
    onPlay: (Source, List<Source>) -> Unit,
    onLink: (DebridService) -> Unit,
    modifier: Modifier,
    /** Anime with a dub/sub preference set: label DUB / DUAL releases. */
    showAudioKind: Boolean = false,
    /** Hold OK on a row: its menu (Play, Add to a debrid cloud). */
    onMenu: ((Source, List<Source>) -> Unit)? = null,
) {
    val l = LocalLayout.current
    val graph = LocalContext.current.graph
    val shown = result?.sources?.filter { it.key !in failed }.orEmpty()
    val hidden = result?.hidden?.filter { it.key !in failed }.orEmpty()
    // "all", "hidden", "p:<scraper>" or "d:<debrid id>".
    var filter by remember { mutableStateOf("all") }
    // The remote is somewhere in the list: more results coming in don't take it back to the top.
    var inside by remember { mutableStateOf(false) }
    val pool = if (filter == "hidden") hidden else shown
    // Real-Debrid and AllDebrid don't say what's cached, so with only those linked nothing gets past Hide uncached.
    val cantCheck = result != null && !result.partial && shown.isEmpty() && hidden.isNotEmpty() && cantTellCached(graph.prefs.hideUncached, result.linkedDebrids)
    val visible = when {
        filter.startsWith("p:") -> shown.filter { filter.removePrefix("p:") in it.providers }
        // A debrid's tab: every row shows and plays through that debrid only.
        filter.startsWith("d:") -> filter.removePrefix("d:").let { id ->
            shown.filter { id in it.cachedOn }.map { if (it.pinned == id) it else it.copy(cachedOn = setOf(id), pinned = id) }
        }
        else -> pool
    }
    val chips = buildList {
        add(Triple("all", "All", shown.size))
        result?.let { r ->
            shown.flatMap { it.cachedOn }.distinct().sorted().forEach { id ->
                add(Triple("d:$id", r.debridNames[id] ?: id.uppercase(), shown.count { id in it.cachedOn }))
            }
        }
        // In the order the add-ons are set up in (Settings › Add-ons), like the search list.
        val setupOrder = graph.scrapers.status.value.map { it.provider }
        shown.flatMap { it.providers }.distinct()
            .sortedBy { p -> setupOrder.indexOf(p).let { i -> if (i < 0) Int.MAX_VALUE else i } }
            .forEach { p -> add(Triple("p:$p", p, shown.count { p in it.providers })) }
        if (hidden.isNotEmpty()) add(Triple("hidden", "Hidden by settings", hidden.size))
    }
    Box(modifier) {
        when {
            result == null -> Loading(Modifier.align(Alignment.Center), "Searching for sources…")
            shown.isEmpty() && hidden.isEmpty() && result.totalFound == 0 && graph.scrapers.nothingAdded() ->
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No sources added yet", color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "ValFlix doesn't come with any sources. Add a Stremio-compatible add-on, your own torrent indexer, Easynews or Usenet in Settings › Add-ons, or your own Plex, Jellyfin or Emby server in Settings › My servers.",
                        color = VF.TextDim, fontSize = l.body, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 480.dp),
                    )
                }
            noImdb && shown.isEmpty() && hidden.isEmpty() -> Text(
                "This title has no IMDb ID yet, so it was searched by name, and nothing was found.",
                color = VF.TextDim, fontSize = l.body,
            )
            shown.isEmpty() && hidden.isEmpty() && result.noDebrid -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                val fr = remember { FocusRequester() }
                Text("Link a debrid service", color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "${result.totalFound} sources were found, but torrents only play through a debrid service. Link one and they'll show up here.",
                    color = VF.TextDim, fontSize = l.body, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 460.dp),
                )
                Spacer(Modifier.height(18.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    graph.debrids.forEachIndexed { i, d ->
                        PillButton(d.name, onClick = { onLink(d) }, focusRequester = if (i == 0) fr else null, primary = i == 0)
                    }
                }
                RequestFocusOnce(fr)
            }
            shown.isEmpty() && hidden.isEmpty() -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("No sources", color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    when {
                        result.totalFound == 0 -> graph.scrapers.status.value.filter { it.said }.take(3).joinToString("\n") { "${it.provider} said: ${it.problem}" }
                            .ifBlank { "None of your add-ons or indexers returned anything for this title." }
                        result.hiddenBySize > 0 -> "${result.totalFound} were found; ${result.hiddenBySize} are over your size limit (Settings › Sources)."
                        result.checkedOn.isEmpty() -> "${result.totalFound} were found, but they're hidden by your filters."
                        else -> "${result.totalFound} were found, but none are cached on " + result.checkedOn.joinToString(", ") + " or they're hidden by your filters."
                    },
                    color = VF.TextDim, fontSize = l.body, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 480.dp),
                )
            }
            else -> Column(Modifier.onFocusChanged { inside = it.hasFocus }) {
                // Filter: everything, one debrid, one scraper, or what your settings hid.
                androidx.compose.foundation.lazy.LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    items(chips.size, key = { chips[it].first }) { i ->
                        val (id, label, count) = chips[i]
                        FilterChip("$label  $count", selected = filter == id) { filter = id }
                    }
                }
                if (filter == "hidden") Text(
                    "Uncached, over your size limit, a quality you turned off, past your best-of-each-quality, 3D, a trailer, or another movie's release. Uncached ones are sent to your debrid to download first.",
                    color = VF.TextFaint, fontSize = l.small, modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                )
                if (visible.isEmpty() && cantCheck) Column(Modifier.padding(12.dp)) {
                    Text(
                        "${hidden.size} sources were found, but " + result.linkedDebrids.joinToString(" and ") { if (it == "RD") "Real-Debrid" else "AllDebrid" } +
                            " doesn't tell apps what's cached, so Hide uncached hid them. You can look at them here: some will play right away, others download first.\n" +
                            "To always see them, turn off Hide uncached in Settings › Sources, or use an add-on link that has your debrid set up in it (it marks what's cached).",
                        color = VF.TextDim, fontSize = l.body, modifier = Modifier.widthIn(max = 560.dp),
                    )
                    Spacer(Modifier.height(14.dp))
                    PillButton("Show them", onClick = { filter = "hidden" }, focusRequester = firstFocus, primary = true)
                } else if (visible.isEmpty()) {
                    Text(
                        if (shown.isEmpty()) "Nothing passed your settings. Open \"Hidden by settings\" to see what was found." else "Nothing here.",
                        color = VF.TextDim, fontSize = l.body, modifier = Modifier.padding(12.dp),
                    )
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 8.dp, horizontal = 8.dp)) {
                        itemsIndexed(visible, key = { _, s -> s.key }) { i, s ->
                            // (Always one of its own: a row that stops being the first keeps the remote.)
                            val own = remember { FocusRequester() }
                            SourceRow(s, result.debridNames, if (i == 0) firstFocus else own, showAudioKind, onLongClick = onMenu?.let { m -> { m(s, visible) } }) { onPlay(s, visible) }
                        }
                    }
                }
                // A row that failed is gone: to the top. New results: only when the remote isn't in the list yet.
                RequestFocusOnce(firstFocus, failed.size)
                // "Show them" is gone once it's pressed: on to the first of them.
                LaunchedEffect(filter) {
                    if (filter == "hidden" && cantCheck) { delay(120); runCatching { firstFocus.requestFocus() } }
                }
                LaunchedEffect(result) {
                    delay(80)
                    if (!inside) runCatching { firstFocus.requestFocus() }
                }
            }
        }
    }
}

/** Colour per debrid so you can tell at a glance where a source plays from. */
private fun debridColor(id: String): Color = when (id) {
    "rd" -> Color(0xFFFF9F43)
    "pm" -> Color(0xFFFF6B6B)
    "ad" -> Color(0xFFFECA57)
    "tb" -> Color(0xFFA29BFE)
    "oc" -> Color(0xFF54A0FF)
    else -> VF.Cached
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceRow(
    s: Source, debridNames: Map<String, String>, focusRequester: FocusRequester?, showAudioKind: Boolean = false,
    onLongClick: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val l = LocalLayout.current
    val prefs = LocalContext.current.graph.prefs
    val cantPlay = remember(s.hash) { com.adamsbuilds.valflix.player.Codecs.CantPlay.all(prefs) }
    Focusable(onClick = onClick, onLongClick = onLongClick, focusRequester = focusRequester, scale = 1.02f, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) { focused ->
        Row(
            Modifier.fillMaxWidth().background(if (focused) Color.White.copy(alpha = 0.22f) else VF.Glass).padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Left column: quality on top, where it plays from underneath.
            Column(Modifier.width(l.rowTitle.value.dp * 7f)) {
                Text(s.quality, color = if (s.quality == "4K") VF.Accent else VF.Text, fontSize = l.rowTitle, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                if (s.isDirect) {
                    Badge("Ready to play", VF.Cached, Color.Black)
                } else if (s.cachedOn.isEmpty()) {
                    Badge("UNCACHED", VF.GlassStrong)
                    // Group sources off: which debrid this uncached row would download on.
                    s.pinned?.let { Spacer(Modifier.height(3.dp)); Badge(debridNames[it] ?: it.uppercase(), debridColor(it), Color.Black) }
                } else {
                    s.cachedOn.sorted().forEach { id ->
                        Badge(debridNames[id] ?: id.uppercase(), debridColor(id), Color.Black)
                        Spacer(Modifier.height(3.dp))
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                Text(s.name, color = VF.Text, fontSize = l.cardTitle, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = l.cardTitle * 1.3f)
                // Which of your cloud's packs it's in, when the file's name doesn't say.
                s.cloud?.item?.takeIf { it.isNotBlank() && !it.equals(s.name, true) && !it.equals(s.name.substringBeforeLast('.'), true) }?.let {
                    Text("In: $it", color = VF.TextDim, fontSize = l.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(5.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (showAudioKind) s.audioKind?.let { Badge(it, VF.Accent, Color.Black) }
                    (com.adamsbuilds.valflix.player.Codecs.unsupportedReason(s.name) ?: cantPlay[s.hash.lowercase()])?.let { Badge("$it · NOT SUPPORTED HERE", VF.Warn, Color.Black) }
                    if (s.cloud != null) Badge("IN YOUR CLOUD", VF.Accent, Color.Black)
                    s.server?.let { Badge(it.kind.label.uppercase(), serverColor(it.kind), Color.Black) }
                    // Named after one episode, but its torrent is a pack by its files: said too, or the pack size makes no sense.
                    val count = if (s.packVideos > 1) " · ${s.packVideos} EPISODES" else ""
                    if (s.pack == "season") Badge("SEASON PACK$count")
                    else if (s.pack == "show") Badge("SHOW PACK$count")
                    else if (count.isNotEmpty()) Badge("FROM A PACK$count")
                    if (s.pack == com.adamsbuilds.valflix.scrape.Collections.PACK) Badge("COLLECTION")
                    s.tags.take(6).forEach { Badge(it) }
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(horizontalAlignment = Alignment.End) {
                if (s.sizeGb > 0) Text("%.2f GB".format(s.sizeGb), color = VF.Text, fontSize = l.meta, fontWeight = FontWeight.SemiBold)
                // In a pack: the size above is this episode's (or movie's) own.
                if (s.packGb > 0) Text("Pack: %.2f GB".format(s.packGb), color = VF.TextDim, fontSize = l.small, maxLines = 1)
                // A server's kind is on its badge, so only its name goes here.
                val servers = LocalContext.current.graph.servers
                Text(
                    s.server?.let { servers.shortName(it).uppercase() } ?: (s.providers.take(2).joinToString(" · ").uppercase() + if (s.providers.size > 2) " +${s.providers.size - 2}" else ""),
                    color = VF.TextFaint, fontSize = l.small, fontWeight = FontWeight.Bold, maxLines = 1,
                )
                if (s.seeders > 0) Text("${s.seeders} seeds", color = VF.TextFaint, fontSize = l.small)
            }
        }
    }
}

@Composable
private fun FilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val l = LocalLayout.current
    Focusable(onClick = onClick, shape = RoundedCornerShape(50), scale = 1.05f, ring = false) { focused ->
        Text(
            label,
            color = when { focused -> Color.Black; selected -> Color.White; else -> VF.TextDim },
            fontSize = l.small, fontWeight = FontWeight.SemiBold, maxLines = 1,
            modifier = Modifier
                .background(when { focused -> Color.White; selected -> VF.GlassStrong; else -> VF.Glass })
                .padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}
