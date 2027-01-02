package com.adamsbuilds.valflix.player

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.adamsbuilds.valflix.accounts.WatchEvent
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.scrape.PassOver
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.cast.CastDevice
import com.adamsbuilds.valflix.cast.CastKind
import com.adamsbuilds.valflix.cast.CastMedia
import com.adamsbuilds.valflix.cast.CastMime
import com.adamsbuilds.valflix.cast.CastFriendly
import com.adamsbuilds.valflix.cast.CastTarget
import com.adamsbuilds.valflix.cast.Chromecast
import com.adamsbuilds.valflix.cast.ChromecastTarget
import com.adamsbuilds.valflix.cast.DlnaTarget
import com.adamsbuilds.valflix.cast.RokuTarget
import com.adamsbuilds.valflix.cast.Ssdp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancel
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.core.AppLog

@OptIn(UnstableApi::class)
private const val SKIP_SHOW_MS = 10_000L

/** How long a picked source gets to start before ValFlix stops waiting for it. */
private const val SWITCH_WAIT_MS = 45_000L
/** How long the sound gets to come right by itself after it couldn't be set up. */
private const val SOUND_WAIT_MS = 4_000L

/** What was connected when TrueHD turned out to need packing. (Names starting "device." stay on this device.) */
private const val PACKED = "device.truehd_packs"
/** Packed TrueHD failed too: not tried again until ValFlix is opened again. */
@Volatile private var refusedPacked = false
/** The day, and what was connected, when TrueHD couldn't be sent out either way ([AudioDecoders.noTrueHd]). */
private const val NO_TRUEHD = "device.truehd_no"
/** Packed TrueHD that was seen moving this often (about 3 s) does work here, whatever stopped it later. */
private const val PACKED_WORKS = 12
/** Seconds between tries when your own server stops answering partway. */
private val SERVER_WAITS = listOf(3, 7, 12, 20, 30)
/** How many copies are tried in a row, when the one playing stops working, before it's left to you. */
private const val MOVES = 5

class PlayerActivity : ComponentActivity() {
    /** The player in use: the normal one (ExoPlayer) or the backup one ([MpvPlayer]). */
    private var player: Player? = null
    private val exoPlayer: ExoPlayer? get() = player as? ExoPlayer
    private lateinit var playerListener: Player.Listener
    /** The player in use, inside its own callbacks (where it's always set). */
    private fun cur(): Player = player!!
    private lateinit var view: PlayerView
    private val handler = Handler(Looper.getMainLooper())
    private var progressKey = ""
    private var meta = ""
    private var type = MediaType.MOVIE
    private var tmdbId = 0
    private var season: Int? = null
    private var episode: Int? = null
    private var reported = false
    /** Trailers don't save resume points or scrobble. */
    private var trailer = false
    private var warnedAudio = false
    private var warnedColours = false
    // Skip intro/recap timeout: which segment is showing, for how long, and whether it timed out.
    private var skipKey: String? = null
    private var skipShownMs = 0L
    private var skipTimedOut = false
    private var videoFailed = false
    /** Started by autoplay: failures go back quietly so the next source can be tried. */
    private var autoplay = false
    private var playUrl = ""
    /** The link the player was opened with (a failure on it goes back quietly with autoplay). */
    private var firstUrl = ""
    /** The link that has actually started playing (reached READY). */
    private var startedUrl: String? = null
    /** Set while a picked source is starting: what to go back to if it won't play. */
    private var switchBack: SwitchBack? = null
    // Getting going again after the connection drops mid-play: how many tries, when, and whether one is running.
    private var recoveries = 0
    private var recoveredAt = 0L
    private var recovering = false
    private var recoverJob: kotlinx.coroutines.Job? = null
    /** Your own server stopped answering, and it's being asked again now and then. */
    private var serverWait = false
    /**
     * The last point and length known while a file was loaded. Leaving while a new link is still
     * starting (or never starts) saves and reports this, so the spot isn't lost.
     */
    private var lastPos = 0L
    private var lastDur = 0L
    /** The resume point there was when this opened (ms, or a percent from an account), and how long this has really played. */
    private var knownMs = 0L
    private var knownPct = 0f
    private var playedMs = 0L
    // Moving on after a copy stopped working partway: the ones that did, how many were tried in a row, the one starting now.
    private val deadCopies = HashSet<String>()
    private var moves = 0
    private var movingTo: com.adamsbuilds.valflix.scrape.Source? = null
    /** A copy stopped for good and Sources is up: nothing's loaded until another one is picked. */
    private var stoppedHere = false
    private var reportedPos = -1L
    /** The debrid service the playing link came from. */
    private var playingVia: String? = null
    /** How far the audio fallbacks have gone on this file (see [recoverAudio]). */
    private var audioStep = 0

    private val osd = OsdState()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** The show/movie this was started from (null for trailers). */
    private var session: Details? = null
    private var segments = Segments()
    private var segmentsAsked = false
    private var guideAsked = false

    /**
     * The age rating (TMDb) and IMDb's Parents Guide in the top left for a few seconds as playback starts
     * (Settings › Playback › Content warnings at the start). Once per play; not for trailers or cloud files.
     */
    private fun showContentGuide() {
        guideAsked = true
        if (trailer || tmdbId <= 0 || !graph.prefs.contentWarnings) return
        val d = session ?: return
        val rating = d.certification.ifBlank { d.info.releases.firstOrNull { it.rating.isNotBlank() }?.rating.orEmpty() }
        scope.launch {
            // Never holds anything up: whatever's in within a few seconds is shown.
            // Long enough for IMDb's second way in if the first doesn't answer.
            val lines = kotlinx.coroutines.withTimeoutOrNull(12_000L) {
                val id = d.imdbId?.takeIf { it.startsWith("tt") } ?: ImdbLookup.find(graph, d)
                if (id == null) { AppLog.i("player", "parents guide: no IMDb id for ${d.item.title}"); emptyList() }
                else ParentsGuide.fetch(id)
            }.orEmpty()
            if (rating.isBlank() && lines.isEmpty()) return@launch
            AppLog.i("player", "content guide: ${rating.ifBlank { "no rating" }}" +
                (if (lines.isEmpty()) ", no parents guide" else " · " + lines.joinToString { "${it.first} ${it.second.lowercase()}" }))
            // If the controls were brought up (the title is top left too): wait for them to go, however
            // long they're kept up with button presses, then show it in their place. Given up only if they're
            // still up two minutes in, when it's no longer "the start".
            var shown = false
            kotlinx.coroutines.withTimeoutOrNull(120_000L) {
                while (true) {
                    androidx.compose.runtime.snapshotFlow { osd.visible || osd.nextCard != null }.first { !it }
                    // Settled for a moment, not just between two presses.
                    kotlinx.coroutines.delay(400L)
                    if (!osd.visible && osd.nextCard == null) { shown = true; break }
                }
            }
            if (!shown) { AppLog.i("player", "content guide not shown: the controls stayed up"); return@launch }
            osd.guide = ContentGuide(rating, lines.take(5))
            kotlinx.coroutines.delay(graph.prefs.contentWarningsMs)
            osd.guide = null
        }
    }
    private var prefetched = false
    /** Watch credits was picked, so the next episode isn't offered again for this play. */
    private var nextDismissed = false
    private var hideAt = 0L
    private var scrubPresses = 0
    private var lastScrubKey = 0L
    private var lastTick = 0L
    private var countdownMs = 0L

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 250)
        }
    }
    private val commitScrub = Runnable { applyScrub() }

    private val saver = object : Runnable {
        override fun run() {
            saveProgress()
            handler.postDelayed(this, 10_000)
        }
    }

    // Home was pressed (or another app opened) with the player open: it stays, paused, for when you're back.
    private var away = false
    /** The video was let go of while away: it loads again, at the same point, on coming back. */
    private var parked = false
    /** Loading again after being away: paused once it's in, not playing by itself. */
    private var stayPaused = false
    private val letGo = Runnable { park("away for a minute") }

    /** The normal player, with what the log and the Info panel follow it by. */
    private fun newExo(videoSource: androidx.media3.datasource.DataSource.Factory, url: String): ExoPlayer {
        val renderers = SyncedRenderersFactory(this, graph.prefs.audioDecoders)
        val exo = ExoPlayer.Builder(this, renderers)
            // Compressed or broken subtitle tracks get unpacked or skipped instead of stopping the video.
            .setMediaSourceFactory(DefaultMediaSourceFactory(videoSource, extractors(url)).setLoadErrorHandlingPolicy(ConnectPolicy()).setSubtitleParserFactory(SafeSubtitleParserFactory()))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .apply {
                // Settings › Buffer size (Standard leaves the player's own buffer as it was).
                if (!trailer) PlayerBuffer.loadControl(graph.prefs.bufferSize)?.let { setLoadControl(it) }
                // Phones and tablets: pause for calls and other apps, and when headphones or Bluetooth
                // disconnect (instead of carrying on through the speaker). TVs are left as they were.
                if (isTouchDevice()) {
                    setAudioAttributes(
                        androidx.media3.common.AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        true,
                    )
                    setHandleAudioBecomingNoisy(true)
                }
            }
            .build()
        // The log says how each play's sound comes out: which audio decoder, or passed straight to the receiver.
        exo.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onAudioDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                AppLog.i("player", "audio decoded by $decoderName")
                audioDecoderName = decoderName
            }
            override fun onVideoDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                if (decoderName != videoDecoderName) AppLog.i("player", "video decoded by $decoderName")
                videoDecoderName = decoderName
            }
            // The picture's colours as the decoder is told them, and what the screen is doing: for HDR that looks washed out.
            override fun onVideoInputFormatChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                val c = format.colorInfo
                val screen = runCatching { window.decorView.display?.let { d -> if (d.isHdr) "an HDR screen" else "a screen without HDR" } }.getOrNull() ?: "?"
                AppLog.i("player", "colours: ${c?.toLogString() ?: "not said"}${if (c?.hdrStaticInfo != null) " with HDR10 details" else ""} · on $screen")
            }
            override fun onBandwidthEstimate(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) {
                bandwidthBps = bitrateEstimate
                startReads++; startBytes += totalBytesLoaded
            }
            override fun onLoadError(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData, error: java.io.IOException, wasCanceled: Boolean) {
                // The player tries again by itself; this says why it had to.
                val now = System.currentTimeMillis()
                if (now - lastLoadErrorLog > 10_000) {
                    lastLoadErrorLog = now
                    AppLog.w("player", "download problem at ${formatMs(eventTime.currentPlaybackPositionMs)}: ${error.javaClass.simpleName} ${error.message?.take(120).orEmpty()} (trying again)")
                }
            }
            override fun onAudioUnderrun(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                noteAudioEvent("audio ran dry (buffer ${bufferSizeMs} ms, ${elapsedSinceLastFeedMs} ms since last fed)")
            }
            override fun onAudioSinkError(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, audioSinkError: Exception) {
                if (audioSinkError is androidx.media3.exoplayer.audio.AudioSink.InitializationException && soundFailedAt == 0L) soundFailedAt = System.currentTimeMillis()
                if (sinkErrorAt == 0L) { sinkErrorAt = System.currentTimeMillis(); AppLog.i("player", "sound: ${SoundReleases.words()}"); androidsReason() }
                noteAudioEvent("audio output error: ${audioSinkError.javaClass.simpleName} ${audioSinkError.message?.take(80).orEmpty()}")
            }
            override fun onAudioTrackInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
                val enc = if (AudioDecoders.packedNow) C.ENCODING_DOLBY_TRUEHD else audioTrackConfig.encoding
                soundFailedAt = 0L
                if (SoundGate.ranOut) AppLog.w("player", "sound: waited ${SoundGate.LIMIT_MS / 1000} s for its track and the screen, then opened anyway")
                val how = if (enc == C.ENCODING_PCM_16BIT || enc == C.ENCODING_PCM_FLOAT || enc == C.ENCODING_PCM_24BIT || enc == C.ENCODING_PCM_32BIT) "as PCM"
                else "passed through to the TV/receiver (${audioEncodingName(enc)}${if (AudioDecoders.packedNow) ", packed by ValFlix" else ""})"
                AppLog.i("player", "audio out: ${Integer.bitCount(audioTrackConfig.channelConfig)} ch at ${audioTrackConfig.sampleRate} Hz, $how")
                if (!trailer) soundSetUp(enc)
                // Set up again while it was already playing: say what happened just before (the likely cause).
                val now = System.currentTimeMillis()
                // (The player often sets the output up twice as it starts or resumes: only count it once
                // playback has run a few seconds.)
                // (Seeking, or a subtitle file being added, also sets it up again: not a real drop.)
                if (audioInits > 0 && wasReady && now - lastLoadAt > 5_000 && firstReadyAt > 0 && now - firstReadyAt > 5_000 &&
                    now - lastSeekAt > 4_000) {
                    val recent = audioEvents.filter { now - it.first < 3_000 }.joinToString("; ") { it.second }
                    AppLog.w("player", "audio output restarted mid-playback at ${formatMs(eventTime.currentPlaybackPositionMs)}" +
                        if (recent.isNotEmpty()) " · just before: $recent" else " · nothing reported just before (likely the TV/soundbar renegotiating audio)")
                }
                audioInits++
                audioOut = "${MediaInfo.channels(Integer.bitCount(audioTrackConfig.channelConfig)) ?: "?"} at ${audioTrackConfig.sampleRate} Hz, " +
                    if (how == "as PCM") "decoded to PCM" else "passed through as ${audioEncodingName(enc)}"
            }
        })
        return exo
    }

    private val pictureSubs = object : Player.Listener {
        override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) { cues = cueGroup.cues; showPictureSubs() }
    }

    /**
     * Another source was picked while the backup player was on: the normal player gets that one, and hands it
     * over again only if it needs to. (Stays with the backup player when that's chosen for everything.)
     */
    private fun backToNormal(mpv: MpvPlayer, url: String): Player {
        if (graph.prefs.playerEngine == "mpv") return mpv
        AppLog.i("player", "back to the normal player for the new source")
        val speed = mpv.playbackParameters
        val exo = newExo(dataSourceFor(url), url)
        mpv.removeListener(playerListener)
        player = exo
        usedMpv = false
        cues = emptyList()
        view.setShutterBackgroundColor(android.graphics.Color.BLACK)
        // Takes the screen from the backup player (which lets go of it first) before that one closes.
        view.player = exo
        mpv.release()
        // Added after the view's own listener, as in onCreate.
        exo.addListener(pictureSubs)
        exo.addListener(playerListener)
        applyLanguagePrefs(exo)
        exo.playbackParameters = speed
        styleSubtitles(view)
        applyAspect()
        return exo
    }

    /** Lets go of the video while ValFlix is in the background: its memory, its connection, and the TV's decoder, which another app may need. */
    private fun park(why: String) {
        val exo = exoPlayer ?: return
        if (!away || parked || castTarget != null || stoppedHere) return
        parked = true
        AppLog.i("player", "in the background: let go of the video at ${formatMs(lastPos)} ($why)")
        // In case ValFlix is closed while away.
        reportNow()
        checkOut()
        exo.stop()
    }

    /**
     * Saves the spot and tells your accounts now, with the player staying open. Near the end it counts as watched, and
     * that's only said once.
     */
    private fun reportNow() {
        saveProgress()
        val watched = spot()?.let { (p, d) -> d > 0 && p >= d * 0.8 } == true
        reportWatch()
        if (!watched) { reported = false; liveSent = null }
    }

    /** Replaced by a newer player while still open underneath it: closed without saving its spot or reporting it. */
    @Volatile private var superseded = false

    companion object {
        /** The player on screen: only one at a time. */
        private var current: java.lang.ref.WeakReference<PlayerActivity>? = null
        /** The Subtitles panel's "Text size" row ([TrackOption.groupIndex]). */
        private const val SUB_SIZE = -50
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android closed ValFlix while it was in the background and is putting the player back: what it was
        // playing from is gone, so ValFlix opens at Home instead (the spot was saved).
        if (savedInstanceState != null && PlaybackSession.details == null && !intent.getBooleanExtra("trailer", false)) return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val url = intent.getStringExtra("url") ?: return finish()
        // Only one player at a time. A second one opening over a player that's still open (not one already
        // closing, like the last episode's) closes the old one quietly: left underneath, it came back when the
        // new one was done, and closing it then saved its old spot over what had just been watched.
        current?.get()?.takeIf { it !== this && !it.isFinishing && !it.isDestroyed }?.let { old ->
            old.superseded = true
            old.player?.pause()
            AppLog.w("player", "a player was still open underneath: closed without saving its spot")
            old.finish()
        }
        current = java.lang.ref.WeakReference(this)
        val title = intent.getStringExtra("title") ?: ""
        val subtitle = intent.getStringExtra("subtitle") ?: ""
        type = MediaType.of(intent.getStringExtra("type")) ?: MediaType.MOVIE
        tmdbId = intent.getIntExtra("tmdb", 0)
        season = intent.getIntExtra("season", -1).takeIf { it >= 0 }
        episode = intent.getIntExtra("episode", -1).takeIf { it >= 0 }
        meta = intent.getStringExtra("meta") ?: ""
        trailer = intent.getBooleanExtra("trailer", false)
        autoplay = intent.getBooleanExtra("autoplay", false)
        if (autoplay && !trailer) {
            val backdrop = meta.split("|").getOrNull(3)?.takeIf { it.isNotBlank() }
            osd.loading = Triple(title, subtitle, com.adamsbuilds.valflix.tmdb.Tmdb.img(backdrop, "w1280"))
        }
        playUrl = url
        firstUrl = url
        if (!trailer) playingVia = graph.sources.lastVia
        AppLog.i("player", "start \"$title\" $subtitle on ${runCatching { android.net.Uri.parse(url).host }.getOrNull()}")
        AppLog.i("player", "sound: ${SoundReleases.words()}")
        val audioUrl = intent.getStringExtra("audioUrl")
        val hls = intent.getBooleanExtra("hls", false)
        progressKey = graph.prefs.progressKey(tmdbId, season, episode)
        // Subtitles downloaded for earlier plays.
        runCatching { java.io.File(cacheDir, "subs").listFiles()?.forEach { it.delete() } }

        val dataSource = dataSourceFor(url)
        // YouTube trailers download a piece at a time (one long download stalls partway).
        val youtubeKey = intent.getStringExtra("youtubeKey")
        fun youtube(what: String): androidx.media3.datasource.DataSource.Factory =
            ChunkedDataSource.Factory(dataSource, what, youtubeKey?.let { key -> { old: String -> Trailers.freshUrl(key, old) } })
        val videoSource: androidx.media3.datasource.DataSource.Factory =
            if (trailer && runCatching { android.net.Uri.parse(url).host.orEmpty() }.getOrDefault("").endsWith("googlevideo.com")) youtube("video")
            else if (discFile(url)) BluRay.Factory(dataSource) else dataSource
        // The TV's own decoders (and passthrough to a receiver) come first; ValFlix's FFmpeg decoder
        // takes audio the TV can't play, and its AV1 decoder video the TV can't (Settings › Audio decoders).
        AudioSync.offsetMs = 0
        AudioDecoders.reset(graph.prefs.audioDecoders)
        Sound.mode = SoundMode.of(graph.prefs.soundMode)
        Listening.on = Listening.of(graph.prefs.listeningOn)
        osd.clock = graph.prefs.clock
        DolbyVision.mode = graph.prefs.dolbyVision
        if (!trailer) {
            soundTakes = SoundSystem.check(this)
            AudioDecoders.packTrueHd = !refusedPacked && graph.prefs.str(PACKED).let { it.isNotBlank() && it == soundTakes }
            skipTrueHd()
            if (AudioDecoders.packTrueHd) AppLog.i("player", "sound: TrueHD goes out packed by ValFlix here (turned down as it is before)")
        }
        runCatching {
            val d = window.decorView.display ?: windowManager.defaultDisplay
            AppLog.i("player", "display: now ${d.mode.physicalWidth}x${d.mode.physicalHeight}@${d.mode.refreshRate} · modes " +
                d.supportedModes.joinToString(", ") { "${it.physicalWidth}x${it.physicalHeight}@${"%.2f".format(java.util.Locale.US, it.refreshRate)}" })
            AppLog.i("player", "screen: ${SoundSystem.screen(this)}")
        }
        DolbyVision.converted = null
        FileRate.fps = 0f
        if (trailer) SoundGate.open() else SoundGate.shut()
        val exo = newExo(videoSource, url)
        player = exo
        runCatching { (getSystemService(AUDIO_SERVICE) as android.media.AudioManager).registerAudioDeviceCallback(audioDevices, handler) }

        view = PlayerView(this).apply {
            player = exo
            keepScreenOn = true
            // ValFlix draws its own controls (PlayerOverlay); the view only shows video + subtitles.
            useController = false
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        }
        // Added after the view's own listener, so picture subtitles are redrawn at the chosen size over what it showed.
        exo.addListener(pictureSubs)
        styleSubtitles(view)
        applyAspect()
        osd.title = title
        osd.subtitle = subtitle
        osd.touch = isTouchDevice()
        // Phones: start noticing Chromecasts now, so they're already listed when Cast is tapped.
        if (osd.touch && !trailer) Chromecast.startDiscovery(this, active = false)
        if (osd.touch) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        session = PlaybackSession.details?.takeIf { !trailer && it.item.id == tmdbId && it.item.type == type }
        // Started by hand (not by the last episode running on): "Are you still watching?" counts afresh.
        if (!PlaybackSession.autoNext) PlaybackSession.inARow = 0
        PlaybackSession.autoNext = false
        // After session: anime audio preferences need to know what's playing.
        applyLanguagePrefs(exo)
        if (session != null && type == MediaType.TV) {
            PlaybackSession.episode?.takeIf { it.season == season && it.number == episode }?.let { osd.epCurrent = it }
        }
        refreshButtons()
        setContent {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                AndroidView({ view }, Modifier.fillMaxSize())
                PlayerOverlay(osd, actions)
                osd.loading?.let { (t, line, art) ->
                    com.adamsbuilds.valflix.ui.LoadingPage(art, t, line, onChoose = { chooseSourceWhileLoading() })
                }
            }
        }
        hideSystemBars()
        // Starts with the controls hidden: OK presses Skip Intro, and the parental guide shows straight away.
        refreshButtons()

        val item = MediaItem.Builder()
            .setUri(url)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).build())
            .setSubtitleConfigurations(if (trailer) emptyList() else streamSubtitles(url))
            .build()
        val mediaItem = if (hls) item.buildUpon().setMimeType(MimeTypes.APPLICATION_M3U8).build() else item
        if (audioUrl != null) {
            // YouTube serves video and audio separately; play them together.
            val factory = DefaultMediaSourceFactory(videoSource, extractors(url)).setLoadErrorHandlingPolicy(ConnectPolicy())
            val audioSource = if (videoSource is ChunkedDataSource.Factory) youtube("audio") else dataSource
            exo.setMediaSource(
                MergingMediaSource(
                    factory.createMediaSource(mediaItem),
                    ProgressiveMediaSource.Factory(audioSource).createMediaSource(MediaItem.fromUri(audioUrl)),
                )
            )
        } else {
            joinedDisc(url, mediaItem)?.let { exo.setMediaSource(it) } ?: exo.setMediaItem(mediaItem)
        }

        val startOver = intent.getBooleanExtra("startOver", false)
        var resumed = false
        // ValFlix's own saved position only while it's the watch provider (a service's comes in as resumePct).
        val ownPoint = if (tmdbId < 0) graph.prefs.str("cloudpos.$tmdbId").split("|").let { p -> p.getOrNull(0)?.toLongOrNull()?.let { it to (p.getOrNull(1)?.toLongOrNull() ?: 0L) } }
        else if (graph.providers.showsLocalProgress) graph.prefs.getProgress(progressKey) else null
        // Another copy of what was just playing: from where that one got to, whatever the accounts had before it.
        val carried = intent.getLongExtra("resumeMs", -1L)
        val pct = intent.getFloatExtra("resumePct", -1f)
        knownMs = when {
            carried >= 0 -> carried
            pct in 2f..92f -> 0L
            else -> graph.prefs.getProgress(progressKey)?.takeIf { (p, d) -> d > 0 && p < d * ResumeSpot.DONE }?.first ?: 0L
        }
        knownPct = if (carried < 0 && pct in 2f..92f) pct else 0f
        if (!trailer && !startOver) (if (carried >= 0) carried to 0L else ownPoint)?.let { (pos, dur) ->
            if (pos > 60_000 && (dur <= 0 || pos.toDouble() / dur < 0.92)) {
                exo.seekTo(pos)
                resumed = true
                Toast.makeText(this, "Resuming from ${formatMs(pos)}", Toast.LENGTH_SHORT).show()
            }
        }
        // A resume point from Trakt/Simkl is a percent, so it's applied once the length is known.
        var pendingPercent = pct.takeIf { !trailer && !startOver && !resumed && carried < 0 && it in 2f..92f }

        playerListener = object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    val before = lastSeekAt
                    lastSeekAt = System.currentTimeMillis()
                    skipShownAt = lastSeekAt
                    AppLog.i("player", "skip: ${formatMs(oldPosition.positionMs)} to ${formatMs(newPosition.positionMs)}" +
                        (if (before > 0) ", ${lastSeekAt - before} ms after the last" else "") + ", sound ${audioEncodingName(outNow)}")
                    // A jump while playing: Now Playing's progress moves to it.
                    if (liveSent == true) liveUpdate(force = true)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) stayPaused = false
                // Paused or resumed by you (not a stall: that keeps playWhenReady on).
                if (liveSent != null) liveUpdate()
            }

            override fun onPlaybackStateChanged(state: Int) {
                noteStall(state)
                if (state == Player.STATE_READY) {
                    stayPaused = false
                    PlaybackEvents.lastStartedUrl = playUrl
                    startedUrl = playUrl
                    switchBack?.let { switched(it) }
                    movingTo?.let { m ->
                        movingTo = null
                        AppLog.i("player", "carrying on with ${m.name.take(80)}")
                        PlaybackSession.rememberKey?.let { graph.prefs.set(it, com.adamsbuilds.valflix.scrape.SavedSource.write(m)) }
                    }
                }
                val pct = pendingPercent
                if (state == Player.STATE_READY && pct != null && cur().duration > 0) {
                    pendingPercent = null
                    val pos = (cur().duration * pct / 100f).toLong()
                    cur().seekTo(pos)
                    Toast.makeText(this@PlayerActivity, "Resuming from ${formatMs(pos)}", Toast.LENGTH_SHORT).show()
                }
                osd.buffering = state == Player.STATE_BUFFERING || state == Player.STATE_IDLE && !stoppedHere
                if (state == Player.STATE_READY && !segmentsAsked && cur().duration > 0) loadSegments(cur().duration)
                if (state == Player.STATE_READY && !guideAsked) showContentGuide()
                if (state == Player.STATE_ENDED) {
                    saveProgress()
                    val next = PlaybackSession.next
                    // Only a real episode ending (not a broken file that stops early) moves on.
                    if (osd.stillWatching != null) return
                    if (next != null && session != null && graph.prefs.nextEpisodeCountdown && !nextDismissed && cur().duration > 5 * 60_000) autoAdvance(next)
                    else closeByBack()
                }
            }

            // The picture is up: the static goes (it also goes once it's really playing, whichever comes first).
            override fun onRenderedFirstFrame() {
                osd.loading = null
                if (skipShownAt > 0) {
                    AppLog.i("player", "skip: picture back after %.1f s at %s".format(java.util.Locale.US, (System.currentTimeMillis() - skipShownAt) / 1000.0, formatMs(cur().currentPosition)))
                    skipShownAt = 0L
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                osd.playing = isPlaying
                if (isPlaying) osd.loading = null
                // Really playing for the first time: Now Playing starts.
                if (isPlaying && liveSent == null) liveUpdate()
                // Paused: keep the controls up.
                if (!isPlaying && cur().playbackState == Player.STATE_READY && osd.nextCard == null) showOsd()
            }

            override fun onTracksChanged(tracks: Tracks) {
                // Old formats (AVI, Xvid/DivX, MPG) go to the backup player before anything plays.
                if (player is ExoPlayer) {
                    val old = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.map { it.getTrackFormat(0) }.firstOrNull(Codecs::isOldVideo)
                    val byName = !tracks.isEmpty && oldFileName()
                    // A Blu-ray disc's file with sound or video only the backup player reads.
                    if (!tracks.isEmpty && discFile(playUrl)) {
                        val missing = BluRay.unreadable ?: when {
                            tracks.groups.none { it.type == C.TRACK_TYPE_VIDEO } -> "no video found"
                            tracks.groups.none { it.type == C.TRACK_TYPE_AUDIO } -> "no sound found"
                            else -> null
                        }
                        if (missing != null && switchToMpv("Blu-ray disc file: $missing", announce = false)) return
                    }
                    if ((old != null || byName) && switchToMpv("old format (${old?.let { Codecs.label(it.sampleMimeType, it.codecs) } ?: "file name"})", announce = false)) return
                }
                selectAddedSubtitle(tracks)
                if (osd.tracksOpen) loadTracks()
                logAudioTracks(tracks)
                logSubtitle(tracks)
                checkLanguages(cur(), tracks)
                if (isFinishing) return
                tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }?.let { g ->
                    (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let {
                        // (The player doesn't pass on what an MKV says, so that's noted while it opens.)
                        val fps = g.getTrackFormat(it).frameRate.takeIf { it > 0f } ?: FileRate.fps
                        // A file that doesn't say: it's measured from the first frames.
                        if (fps > 0f) { measuredFps = fps; matchFrameRate(fps, "from the file") } else measureFrameRate()
                    }
                }
                openSound(tracks)
                // Video this device can't decode (AV1 on a SHIELD, say) would play as sound over a black
                // screen: treat it as a failed source, so autoplay moves on to the next one.
                val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                // 4K AV1 would only reach a decoder running on the CPU (ValFlix's or mpv's), which can't
                // keep up: skip it. (The backup player itself, when chosen in Settings, is left to try.)
                val tooHeavy = player !is MpvPlayer && video.isNotEmpty() && video.all { Codecs.av1TooHeavy(it.getTrackFormat(0)) }
                val unplayable = Codecs.videoUnplayable(video.map { it.getTrackSupport(0) to it.getTrackFormat(0) })
                if (!trailer && !videoFailed && video.isNotEmpty() && (tooHeavy || unplayable)) {
                    videoFailed = true
                    val f = video.first().getTrackFormat(0)
                    val codec = Codecs.label(f.sampleMimeType, f.codecs)
                    AppLog.w("player", "can't play $codec video (${f.width}x${f.height}) on this device")
                    // The next search knows, whatever the name says (or doesn't).
                    if (player !is MpvPlayer) PlaybackSession.playingHash?.let { Codecs.CantPlay.add(graph.prefs, it, if (Codecs.isHigh10(f)) "10-BIT H.264" else codec) }
                    // The TV can't decode it: the backup player (mpv) can, in software.
                    if (!tooHeavy && switchToMpv("$codec video (${f.width}x${f.height})")) return
                    if (revertSwitch("$codec video")) return
                    if (movingTo != null && copyDied("$codec video")) return
                    Toast.makeText(this@PlayerActivity, "This device can't play $codec video. Skipping this source.", Toast.LENGTH_LONG).show()
                    tryAnotherSource()
                    return
                }
                val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                // Sound of a kind the player doesn't know isn't even listed (DTS-UHD, on IMAX Enhanced copies).
                val unknownSound = audio.isEmpty() && video.isNotEmpty() && !trailer && player is ExoPlayer
                if (unknownSound && !warnedAudio) AppLog.w("player", "no sound in this file that ValFlix can open" + if (PassOver.newDts(nowName())) " (named as DTS-UHD)" else "")
                if (player is ExoPlayer && (unknownSound || audio.isNotEmpty() && audio.none { it.isSupported }) &&
                    passOver(PassOver.BACKUP, "has no sound this device can play")) return
                if (!warnedColours && !trailer && player is ExoPlayer && video.any { g -> DolbyVision.profile(g.getTrackFormat(0)) == 5 } && graph.sources.noDolby()) {
                    warnedColours = true
                    AppLog.w("player", "Dolby Vision only, and this screen doesn't show it: wrong colors")
                    Toast.makeText(this@PlayerActivity, "This copy is Dolby Vision only, so its colors look wrong on this TV. Try an HDR10 or SDR one.", Toast.LENGTH_LONG).show()
                }
                if (!warnedAudio && unknownSound) {
                    warnedAudio = true
                    Toast.makeText(
                        this@PlayerActivity,
                        if (PassOver.newDts(nowName())) "This copy's sound is DTS-UHD, which ValFlix can't play. Try another source." else "There's no sound in this copy that ValFlix can play. Try another source.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                if (!warnedAudio && audio.isNotEmpty() && audio.none { it.isSupported }) {
                    warnedAudio = true
                    Toast.makeText(
                        this@PlayerActivity,
                        "This device can't play this file's audio. Try another source or an external player.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                AppLog.e("player", "${error.errorCodeName} on ${runCatching { java.net.URI(playUrl).host }.getOrNull()}: ${error.message}", error.cause)
                if (ConnectPolicy.isConnectFailure(error)) checkInternet(runCatching { java.net.URI(playUrl).host }.getOrNull())
                // Already moving on (an unplayable video was spotted first): nothing more to do here.
                if (isFinishing) return
                // In the background (another app took the decoder, the link ran out): loaded again on coming back.
                if (away && castTarget == null && exoPlayer != null) { park(error.errorCodeName); return }
                // The audio decoder or output failed: carry on from the same point with another one.
                if (recoverAudio(error)) return
                // Packed TrueHD that opened but stopped moving holds the whole film up: that's the sound, not the copy.
                if (!trailer && error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT && AudioDecoders.packedNow && player is ExoPlayer &&
                    nextSound(MimeTypes.AUDIO_TRUEHD, error.errorCodeName)) return
                // A WMV or the like, which the normal player can't open at all: the backup player can.
                if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED &&
                    (oldFileName() || Codecs.isOldFile(com.adamsbuilds.valflix.debrid.FilePick.lastPicked)) &&
                    switchToMpv("a file the normal player can't open", announce = false)
                ) return
                // A Blu-ray disc's file it couldn't read after all.
                if (error.errorCode in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED &&
                    discFile(playUrl) && switchToMpv("a Blu-ray disc file the normal player can't read", announce = false)
                ) return
                // The TV's video decoder failed: carry on in the backup player (mpv).
                if (videoDecoderFailed(error) && switchToMpv("video decoder: ${error.errorCodeName}")) return
                // A debrid's link refused before anything played: the same source through another debrid.
                if (!trailer && startedUrl != playUrl && startElsewhere(error)) return
                // A source picked from Sources that won't start: back to the one that was playing.
                if (revertSwitch(error.errorCodeName)) return
                // The connection dropped after it was playing: reconnect, or get a fresh link, and carry on.
                if (!trailer && startedUrl == playUrl && recover(error)) return
                // It had been playing: your place is kept, and another copy carries on from it.
                if (copyDied(error.errorCodeName)) return
                PlaybackEvents.lastFailedUrl = playUrl
                if (autoplay && playUrl == firstUrl && startedUrl != playUrl) {
                    finish()
                    return
                }
                Toast.makeText(
                    this@PlayerActivity,
                    if (discFile(playUrl)) "This is a full Blu-ray disc copy, and it wouldn't play. Try another source."
                    else "Playback failed (${error.errorCodeName}). Try another source or an external player.",
                    Toast.LENGTH_LONG,
                ).show()
                finish()
            }
        }
        exo.addListener(playerListener)
        // Settings › Player: the backup player for everything.
        // (Debug builds: the playback test can ask for the backup player with an "engine" extra.)
        val engine = intent.getStringExtra("engine")?.takeIf { com.adamsbuilds.valflix.BuildConfig.DEBUG } ?: graph.prefs.playerEngine
        if (!trailer && engine == "mpv" && MpvPlayer.available) {
            switchToMpv("chosen in Settings", announce = false)
            handler.postDelayed(saver, 10_000)
            handler.post(ticker)
            return
        }
        exo.playWhenReady = true
        exo.prepare()
        handler.postDelayed(saver, 10_000)
        handler.post(ticker)
    }

    // ---------------------------------------------------------------- on-screen controls

    private val actions = OsdActions(
        toggleVisible = { if (osd.visible) hideOsd() else showOsd() },
        button = { b -> showOsd(); osd.zone = Zone.BUTTONS; osd.button = osd.buttons.indexOf(b).coerceAtLeast(0); press(b) },
        seekFraction = { f, commit ->
            val p = player
            if (p != null && p.duration > 0) {
                showOsd()
                val to = (p.duration * f).toLong()
                if (commit) { osd.scrubTo = null; if (canSeek()) p.seekTo(to) } else osd.scrubTo = to
            }
        },
        skip = { skipSegment() },
        nextChoice = { choose -> if (choose == 1) PlaybackSession.next?.let { playEpisode(it) } else dismissNext() },
        stillChoice = { stillChoice(it) },
        // A tab (row -1) switches panel; a row picks that option.
        pickTrack = { col, row -> if (row < 0) switchPanel(col) else { osd.trackColumn = col; osd.trackRow = row; selectTrack() } },
        pickEpisode = { i -> osd.epIndex = i; osd.epList.getOrNull(i)?.let { playEpisode(it) } },
        season = { d -> changeSeason(d) },
        closePanels = { osd.tracksOpen = false; osd.episodesOpen = false; osd.sourcesOpen = false; osd.subsOpen = false; osd.infoOpen = false; closeCastList() },
        back = { closeByBack() },
        pickSource = { i -> osd.srcIndex = i; switchSource(i) },
        pickSub = { i -> osd.subsIndex = i; pickSubtitle(i) },
        seekTap = { dir, taps -> seekTap(dir, taps) },
        anotherSource = { tryAnotherSource() },
        openCast = { openCast() },
        pickCast = { i -> osd.castDevices.getOrNull(i)?.let { castTo(it) } },
        castControl = { castControl(it) },
        castSeek = { f -> if (osd.castDur > 0) castControlSeek((osd.castDur * f).toLong()) },
        addRoku = { askRokuAddress() },
    )

    // ---- Casting (phones): DLNA TVs, Rokus and Chromecasts ----

    private var castTarget: CastTarget? = null
    private var castPoll: kotlinx.coroutines.Job? = null
    private var castSearch: kotlinx.coroutines.Job? = null
    /** The device has reported playing at least once (until then its position and "stopped" mean nothing). */
    private var castSeenPlaying = false

    private fun openCast() {
        if (osd.casting != null || trailer) return
        hideOsd()
        osd.castOpen = true
        osd.castBusy = null
        osd.castDevices = emptyList()
        osd.castSearching = true
        Chromecast.startDiscovery(this, active = true)
        castSearch?.cancel()
        castSearch = scope.launch {
            // Keeps looking for as long as the list is open: each round asks the network again
            // (and checks every address for a Roku now and then), and anything found stays listed.
            val known = LinkedHashMap<String, CastDevice>()
            val logged = HashSet<String>()
            fun publish() {
                osd.castDevices = (known.values + Chromecast.devices(this@PlayerActivity)).distinctBy { it.id }
                osd.castDevices.filter { logged.add(it.id) }.forEach { AppLog.i("cast", "listed: ${it.name} (${it.kind.label})") }
            }
            var round = 0
            while (osd.castOpen) {
                val scan = round % 4 == 0
                val search = async { runCatching { Ssdp.devices(this@PlayerActivity, savedRokus(), scan) }.getOrDefault(emptyList()) }
                while (!search.isCompleted) { publish(); delay(500) }
                search.await().forEach { known[it.id] = it }
                publish()
                round++
            }
        }
    }

    /** Rokus added by IP address (kept, and checked each time the list opens). */
    private fun savedRokus(): List<String> = graph.prefs.str("cast.roku_ips").split(',').map { it.trim() }.filter { it.isNotBlank() }

    private fun askRokuAddress() {
        val input = android.widget.EditText(this).apply {
            hint = "192.168.1.50"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(savedRokus().lastOrNull().orEmpty())
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Roku's IP address")
            .setMessage("On the Roku: Settings › Network › About › IP address")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val ip = input.text.toString().trim()
                if (!Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(ip)) {
                    Toast.makeText(this, "That doesn't look like an IP address (like 192.168.1.50).", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                scope.launch {
                    val roku = Ssdp.rokuAt(ip)
                    if (roku == null) {
                        AppLog.w("cast", "no Roku answered at $ip")
                        Toast.makeText(this@PlayerActivity, "No Roku answered at $ip. Check the address, and that Control by mobile apps is set to Enabled.", Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    graph.prefs.set("cast.roku_ips", (savedRokus() + ip).distinct().joinToString(","))
                    AppLog.i("cast", "Roku added by hand: ${roku.name} at $ip")
                    osd.castDevices = (listOf(roku) + osd.castDevices).distinctBy { it.id }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun closeCastList() {
        if (!osd.castOpen) return
        osd.castOpen = false
        castSearch?.cancel()
        if (osd.casting == null) Chromecast.startDiscovery(this, active = false)
    }

    private fun castTo(device: CastDevice) {
        val p = player ?: return
        if (osd.castBusy != null) return
        osd.castBusy = "Connecting to ${device.name}…"
        val target: CastTarget = when (device.kind) {
            CastKind.DLNA -> DlnaTarget(device)
            CastKind.ROKU -> RokuTarget(device)
            CastKind.CHROMECAST -> ChromecastTarget(this, device)
        }
        val startMs = p.currentPosition
        val playing = PlaybackSession.sources.firstOrNull { it.key == PlaybackSession.playingHash }
        val srcName = playing?.name ?: playUrl
        val poster = session?.item?.posterPath?.let { com.adamsbuilds.valflix.tmdb.Tmdb.img(it, "w500") }
        // The audio playing now (exact), else what the name says.
        val audioMime = runCatching {
            p.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                ?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).sampleMimeType } }
        }.getOrNull()
        val audio = audioMime?.let { CastFriendly.audioFromMime(it) } ?: CastFriendly.audioFromName(srcName)
        val videoMime = runCatching {
            p.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
                ?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).sampleMimeType } }
        }.getOrNull()
        scope.launch {
            var url = playUrl
            var name = srcName
            var note: String? = null
            if (!CastFriendly.friendly(device.kind, srcName, audio, videoMime)) {
                // Won't play properly on the device (no sound, say): cast a version that will.
                val why = when {
                    audio == CastFriendly.Audio.BAD -> "its ${if (audioMime?.contains("true", true) == true || srcName.contains("truehd", true)) "TrueHD" else "DTS"} audio has no sound there"
                    CastFriendly.container(srcName) == "avi" -> "AVI files don't play there"
                    device.kind == CastKind.ROKU && CastFriendly.hevc(srcName, videoMime) -> "its HEVC (x265) video often won't play there"
                    else -> "its Dolby Vision picture shows wrong colours there"
                }
                val alt = CastFriendly.pick(device.kind, PlaybackSession.sources, PlaybackSession.playingHash?.substringBefore('@'), playing?.quality.orEmpty())
                val q = PlaybackSession.query
                val r = if (alt != null && q != null) { osd.castBusy = "Finding a version that plays on ${device.name}…"; graph.sources.resolve(alt, q) } else null
                if (alt != null && r != null) {
                    url = r.first
                    name = alt.name
                    note = "Cast a version that plays on ${device.name}: ${alt.name.take(70)}"
                    AppLog.i("cast", "current file won't suit ${device.name} ($why): casting ${alt.name.take(100)} instead")
                } else {
                    note = "This file may not play properly on ${device.name}: $why, and no other source suits it better."
                    AppLog.w("cast", "current file won't suit ${device.name} ($why), and no friendlier source: casting it anyway")
                }
                osd.castBusy = "Connecting to ${device.name}…"
            }
            val media = CastMedia(url, osd.title, osd.subtitle, poster, CastMime.of(name))
            val ok = runCatching { target.start(media, startMs) }.getOrElse { AppLog.e("cast", "couldn't start on ${device.name}", it); false }
            osd.castBusy = null
            if (!ok) {
                Toast.makeText(this@PlayerActivity, target.problem ?: "Couldn't start it on ${device.name}.", Toast.LENGTH_LONG).show()
                return@launch
            }
            note?.let { Toast.makeText(this@PlayerActivity, it, Toast.LENGTH_LONG).show() }
            castStoppedReads = 0
            // The audio named is what was playing here; a swapped-in version's audio is only known from its name.
            val castAudio = if (name == srcName) "audio ${audioMime ?: audio.name.lowercase()}, video ${videoMime ?: "?"}"
                else "swapped in (audio by name: ${CastFriendly.audioFromName(name).name.lowercase()}, ${if (CastFriendly.hevc(name)) "HEVC" else "not HEVC"} by name)"
            AppLog.i("cast", "casting to ${device.name} (${device.kind.label}, ${media.mime}, $castAudio) from ${formatMs(startMs)}")
            player?.pause()
            castTarget = target
            castSeenPlaying = false
            closeCastList()
            osd.casting = device
            osd.castCanSeek = target.canSeek
            osd.castPos = if (target.canSeek) startMs else 0L
            osd.castDur = p.duration.coerceAtLeast(0L)
            osd.castPlaying = true
            castPoll?.cancel()
            castPoll = scope.launch { while (true) { delay(1000); pollCast() } }
        }
    }

    private suspend fun pollCast() {
        val t = castTarget ?: return
        // No answer (the phone asleep, the device busy) changes nothing.
        val st = runCatching { t.status() }.getOrNull() ?: return
        if (st.playing) castSeenPlaying = true
        if (st.durationMs > 0) osd.castDur = st.durationMs
        // A 0:00 reading is the device between states, never a real spot: the last one is kept.
        if (castSeenPlaying && st.positionMs > 0) osd.castPos = st.positionMs
        osd.castPlaying = st.playing
        // Over only near the real end, or when the device keeps saying it's stopped (5 s in a row).
        if (castSeenPlaying && st.finished) castStoppedReads++ else castStoppedReads = 0
        val nearEnd = osd.castDur > 0 && osd.castPos >= osd.castDur - 90_000
        if (castStoppedReads >= (if (nearEnd) 1 else 5)) {
            AppLog.i("cast", "${t.device.name} stopped playing at ${formatMs(osd.castPos)}")
            endCast(stopDevice = false)
        }
    }
    private var castStoppedReads = 0

    private fun castControl(what: String) {
        val t = castTarget ?: return
        when (what) {
            "toggle" -> {
                val playing = osd.castPlaying
                osd.castPlaying = !playing
                scope.launch {
                    runCatching { if (playing) t.pause() else t.resume() }
                    t.problem?.let { Toast.makeText(this@PlayerActivity, it, Toast.LENGTH_LONG).show() }
                }
            }
            "back" -> castControlSeek((osd.castPos - 30_000).coerceAtLeast(0))
            "fwd" -> castControlSeek(osd.castPos + 30_000)
            "stop" -> endCast(stopDevice = true)
        }
    }

    private fun castControlSeek(ms: Long) {
        val t = castTarget ?: return
        if (!t.canSeek) return
        osd.castPos = ms
        scope.launch { runCatching { t.seekTo(ms) } }
    }

    /** Back to playing here, from where the TV got to. */
    private fun endCast(stopDevice: Boolean) {
        val t = castTarget ?: return
        castPoll?.cancel()
        castTarget = null
        val pos = osd.castPos
        osd.casting = null
        Chromecast.stopDiscovery(this)
        scope.launch {
            runCatching { if (stopDevice) t.stop() else t.release() }
            t.stopNote?.let { Toast.makeText(this@PlayerActivity, it, Toast.LENGTH_LONG).show() }
        }
        if (castSeenPlaying && pos > 0) player?.seekTo(pos)
        showOsd()
        AppLog.i("cast", "stopped casting to ${t.device.name} at ${formatMs(pos)}")
    }

    private fun refreshButtons() {
        val list = mutableListOf(OsdButton.PLAY)
        if (session != null && type == MediaType.TV) list += OsdButton.EPISODES
        if (!trailer && PlaybackSession.sources.size > 1 && PlaybackSession.query != null) list += OsdButton.SOURCES
        list += listOf(OsdButton.AUDIO, OsdButton.SUBS, OsdButton.VIDEO)
        // Phones and tablets have Info in the top bar instead.
        if (!osd.touch) list += OsdButton.INFO
        if (session != null && PlaybackSession.next != null) list += OsdButton.NEXT
        if (list != osd.buttons) {
            val current = osd.buttons.getOrNull(osd.button)
            osd.buttons = list
            osd.button = current?.let { list.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        }
    }

    private fun showOsd(zone: Zone? = null) {
        if (!osd.visible) {
            osd.visible = true
            osd.zone = zone ?: Zone.SEEK
        } else if (zone != null) osd.zone = zone
        refreshButtons()
        hideAt = System.currentTimeMillis() + 5_000
    }

    private fun hideOsd() {
        osd.visible = false
        osd.scrubTo = null
        handler.removeCallbacks(commitScrub)
    }

    private fun press(b: OsdButton) {
        val p = player ?: return
        when (b) {
            OsdButton.PLAY -> if (stoppedHere) openSources() else if (p.isPlaying) p.pause() else { if (p.playbackState == Player.STATE_ENDED) p.seekTo(0); p.play() }
            OsdButton.EPISODES -> openEpisodes()
            OsdButton.SOURCES -> openSources()
            OsdButton.AUDIO -> openTracks(0)
            OsdButton.SUBS -> openTracks(1)
            OsdButton.VIDEO -> openTracks(2)
            OsdButton.NEXT -> PlaybackSession.next?.let { playEpisode(it) }
            OsdButton.INFO -> { osd.info = buildInfo(); osd.infoRow = 0; osd.infoOpen = true }
        }
    }

    // Your own server: told what's playing, on every change and every 10 seconds.
    private var checkedIn = ""
    private var checkedInAt = 0L

    private fun checkIn(p: Player, now: Long) {
        if (trailer || superseded || stoppedHere || !graph.servers.checksIn(playUrl)) return
        val (pos, dur, state) = when {
            castTarget != null -> if (!castSeenPlaying || osd.castDur <= 0) return else Triple(osd.castPos, osd.castDur, if (osd.castPlaying) "playing" else "paused")
            !wasReady || p.duration <= 0 -> return
            // A drop being reconnected is still someone watching.
            !p.playWhenReady || p.playbackState == Player.STATE_ENDED -> Triple(p.currentPosition, p.duration, "paused")
            else -> Triple(p.currentPosition, p.duration, if (p.playbackState == Player.STATE_READY) "playing" else "buffering")
        }
        // A change that's only a blink (a skip, a moment's wait) doesn't need telling.
        val wait = if (checkedIn.isEmpty()) 0L else if (state != checkedIn) 1_000L else 10_000L
        if (now - checkedInAt < wait) return
        checkedIn = state
        checkedInAt = now
        graph.servers.checkIn(playUrl, state, pos, dur)
    }

    /** This play of the file is over: the server can let go of it. */
    private fun checkOut() {
        if (checkedIn.isEmpty()) return
        checkedIn = ""
        val (pos, dur) = if (castTarget != null && osd.castDur > 0) osd.castPos to osd.castDur else lastPos to lastDur
        graph.servers.checkIn(playUrl, "stopped", kept(pos, dur), dur)
    }

    /** Runs four times a second: time/bar, Skip intro, the next-episode card, prefetching, auto-hide. */
    private fun tick() {
        val p = player ?: return
        val now = System.currentTimeMillis()
        val elapsed = if (lastTick == 0L) 0L else now - lastTick
        lastTick = now
        osd.position = p.currentPosition
        osd.duration = p.duration.coerceAtLeast(0)
        if (p.duration > 0 && wasReady) { lastPos = p.currentPosition; lastDur = p.duration }
        if (p.isPlaying) playedMs += elapsed.coerceIn(0L, 1_000L)
        checkIn(p, now)
        osd.buffered = p.bufferedPosition
        osd.playing = p.isPlaying
        // A minute of smooth playback after reconnecting: the next drop gets its two tries again.
        if (recoveries > 0 && p.isPlaying && now - recoveredAt > 60_000) recoveries = 0
        if (moves > 0 && movingTo == null && p.isPlaying && now - switchAt > 60_000) moves = 0
        if (osd.visible && p.isPlaying && osd.scrubTo == null && now > hideAt && !osd.tracksOpen && !osd.episodesOpen && !osd.sourcesOpen && !osd.subsOpen && !osd.infoOpen) hideOsd()
        if (osd.infoOpen && now - infoAt >= 1000) { infoAt = now; osd.info = buildInfo() }
        checkReleases(now)
        // Waiting for another copy to be picked: nothing's playing to look after.
        if (stoppedHere) return
        stillStalled(p, now)
        if (p is ExoPlayer && packedStuck(p, now)) return
        if (p is ExoPlayer && stuckWithData(p, now)) return
        if (neverStarted(p, elapsed)) return
        // A picked source that hasn't even got as far as its length in 45 s isn't going to start.
        if (switchBack != null && p is ExoPlayer && now - switchAt > SWITCH_WAIT_MS && p.duration == C.TIME_UNSET && p.playerError == null) {
            if (revertSwitch("nothing came in for ${SWITCH_WAIT_MS / 1000} s")) return
        }
        if (movingTo != null && !recovering && p is ExoPlayer && now - switchAt > SWITCH_WAIT_MS && p.duration == C.TIME_UNSET && p.playerError == null) {
            if (copyDied("nothing came in for ${SWITCH_WAIT_MS / 1000} s")) return
        }
        if (trailer) return
        // Waiting for an answer: the credits behind it would bring the next-episode card straight back.
        if (osd.stillWatching != null) { osd.nextCard = null; osd.skipLabel = null; return }

        val pos = p.currentPosition
        val dur = p.duration
        // Skip intro / recap. Like the next-episode card it times out: after 10 seconds on screen
        // (controls hidden, playing) it goes away; bringing up the controls shows it again.
        val segment = if (!graph.prefs.skipIntroButton) null else
            segments.recap?.takeIf { pos >= it.start && pos < it.end - 1_500 }?.let { "Skip Recap" to it.start }
                ?: segments.intro?.takeIf { pos >= it.start && pos < it.end - 1_500 }?.let { "Skip Intro" to it.start }
        val segmentKey = segment?.let { "${it.first}@${it.second}" }
        if (segmentKey != skipKey) { skipKey = segmentKey; skipShownMs = 0L; skipTimedOut = false }
        if (segment != null && !osd.visible && p.isPlaying && !skipTimedOut) {
            skipShownMs += elapsed.coerceIn(0L, 1_000L)
            if (skipShownMs >= SKIP_SHOW_MS) skipTimedOut = true
        }
        osd.skipProgress = (skipShownMs.toFloat() / SKIP_SHOW_MS).coerceIn(0f, 1f)
        osd.skipLabel = segment?.first?.takeIf { osd.visible || !skipTimedOut }
        if (osd.skipLabel == null && osd.zone == Zone.SKIP) osd.zone = Zone.SEEK

        val next = PlaybackSession.next
        if (session == null || next == null || dur <= 0 || !graph.prefs.nextEpisodeCountdown) return
        refreshButtons()
        // Only once the episode is really ending: a proper length (over 5 minutes), past the halfway
        // point, and at the credits (from the segment databases) or the last 40 seconds.
        if (dur <= 5 * 60_000 || pos < dur / 2) return
        val trigger = creditsAt(dur)
        if (!prefetched && pos >= maxOf(dur / 2, minOf(trigger - 3 * 60_000, dur - 4 * 60_000))) {
            prefetched = true
            PlaybackSession.prefetchNext(graph)
        }
        if (osd.nextCard == null) {
            if (!nextDismissed && pos >= trigger && pos < dur - 1_000 && osd.scrubTo == null) {
                val secs = ((dur - pos) / 1000).coerceIn(3, 10).toInt()
                osd.nextTotal = secs
                osd.nextCountdown = secs
                countdownMs = secs * 1000L
                osd.nextFocus = 1
                osd.nextCard = next
                hideOsd()
            }
        } else {
            // Moved back before the credits: put the card away (it comes back when they start again).
            if (pos < trigger - 2_000) { osd.nextCard = null; return }
            if (p.isPlaying) {
                countdownMs -= elapsed
                osd.nextCountdown = ((countdownMs + 999) / 1000).toInt().coerceAtLeast(0)
                if (countdownMs <= 0) autoAdvance(next)
            }
        }
    }

    /**
     * The next episode starting on its own. After [Prefs.stillWatchingAfter] in a row with no button
     * pressed, it waits for "Are you still watching?" instead.
     */
    private fun autoAdvance(next: com.adamsbuilds.valflix.tmdb.Episode) {
        if (osd.stillWatching != null) return
        val limit = graph.prefs.stillWatchingAfter
        if (limit > 0 && PlaybackSession.inARow + 1 >= limit) {
            AppLog.i("player", "asking \"Are you still watching?\" after ${PlaybackSession.inARow + 1} episodes in a row")
            osd.nextCard = null
            player?.pause()
            hideOsd()
            osd.stillFocus = 0
            osd.stillWatching = next
            return
        }
        PlaybackSession.inARow += 1
        PlaybackSession.autoNext = true
        playEpisode(next)
    }

    private fun stillChoice(choice: Int) {
        val next = osd.stillWatching ?: return
        osd.stillWatching = null
        PlaybackSession.inARow = 0
        if (choice == 0) playEpisode(next) else closeByBack()
    }

    /** Any button or touch: someone's there, so the "still watching" count starts again. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (osd.stillWatching == null) PlaybackSession.inARow = 0
    }

    private fun dismissNext() {
        nextDismissed = true
        osd.nextCard = null
    }

    /**
     * Whether this file can be jumped around in. Some MKVs have no seek index: a jump then starts the file
     * over, so it's not made, and you're told why (once per file) instead.
     */
    private var toldNoSeek = false
    private fun canSeek(): Boolean {
        val p = player ?: return false
        if (p.isCurrentMediaItemSeekable || p.duration <= 0) return true
        if (!toldNoSeek) {
            toldNoSeek = true
            AppLog.i("player", "a skip or seek was asked for, but this file has no seek index")
            android.widget.Toast.makeText(this, "This file can't skip or seek (it has no index to jump by). Another source of it will.", android.widget.Toast.LENGTH_LONG).show()
        }
        return false
    }

    private fun skipSegment() {
        val p = player ?: return
        val pos = p.currentPosition
        val target = listOfNotNull(segments.recap, segments.intro).firstOrNull { pos >= it.start && pos < it.end }?.end ?: return
        osd.skipLabel = null
        if (canSeek()) p.seekTo(target)
    }

    private fun loadSegments(durationMs: Long) {
        segmentsAsked = true
        // A file from your debrid cloud that isn't matched to a title has nothing to look up.
        if (trailer || tmdbId < 0) return
        val d = session
        // A disc whose movie is split over files that couldn't be joined: only a piece of it is playing.
        if (type == MediaType.MOVIE && discFile(playUrl) && d != null && d.runtime > 0 && durationMs < d.runtime * 60_000L * 3 / 4) {
            AppLog.w("player", "disc: only ${formatMs(durationMs)} of a ${d.runtime} min movie")
            Toast.makeText(this, "This Blu-ray disc has the movie split into several files, and only part of it can play. Try another source.", Toast.LENGTH_LONG).show()
        }
        val imdb = d?.imdbId
        val anime = d?.takeIf { it.isAnime }?.let { (it.altTitles.firstOrNull() ?: it.item.title) }
        scope.launch {
            segments = runCatching {
                SegmentDb.fetch(tmdbId, imdb, type == MediaType.MOVIE, season, episode, durationMs, anime)
            }.getOrDefault(Segments())
            AppLog.i("player", "length ${formatMs(durationMs)}" +
                (segments.intro?.let { ", intro ${formatMs(it.start)}–${formatMs(it.end)}" } ?: if (type == MediaType.MOVIE) "" else ", no intro found") +
                (segments.recap?.let { ", recap ${formatMs(it.start)}–${formatMs(it.end)}" } ?: "") +
                (segments.creditsStart?.let { ", credits at ${formatMs(it)}" } ?: "") +
                // A file with no index to jump by (some MKVs): skipping and seeking start it over instead.
                (if (player?.isCurrentMediaItemSeekable == false) " · this file can't be jumped around in (no seek index)" else ""))
        }
    }

    // Left/Right on the bar: each press moves further the more of them come in a row; the
    // video jumps there once they stop (or OK is pressed).
    private fun scrub(dir: Int, repeat: Int) {
        val p = player ?: return
        val dur = p.duration
        if (dur <= 0) return
        val now = System.currentTimeMillis()
        scrubPresses = if (now - lastScrubKey < 700) scrubPresses + 1 else 0
        lastScrubKey = now
        val n = maxOf(scrubPresses, repeat)
        val step = when {
            n < 4 -> 10_000L
            n < 10 -> 20_000L
            n < 20 -> 45_000L
            else -> 90_000L
        }
        val from = osd.scrubTo ?: p.currentPosition
        osd.scrubTo = (from + dir * step).coerceIn(0, dur - 1_000)
        handler.removeCallbacks(commitScrub)
        handler.postDelayed(commitScrub, 900)
    }

    private fun applyScrub() {
        handler.removeCallbacks(commitScrub)
        val to = osd.scrubTo ?: return
        // Right after another skip it waits a moment; the time on screen is already where it's going.
        val room = SkipRoom.wait(System.currentTimeMillis() - lastSeekAt)
        if (room > 0) {
            hideAt = maxOf(hideAt, System.currentTimeMillis() + 4_000)
            handler.postDelayed(commitScrub, room)
            return
        }
        osd.scrubTo = null
        if (canSeek()) player?.seekTo(to)
        hideAt = System.currentTimeMillis() + 4_000
    }

    // ---------------------------------------------------------------- frame rate

    private var frameRateDone = false
    /** The frame rate measured from the video itself, when the file didn't say (0 = not measured). */
    private var measuredFps = 0f
    private var fpsListener: androidx.media3.exoplayer.video.VideoFrameMetadataListener? = null

    /**
     * Times the first frames as they're shown and works out the frame rate from the gaps between
     * them, snapped to the usual rates (23.976, 24, 25, 29.97…). Then matches the screen to it.
     */
    private fun measureFrameRate() {
        val exo = exoPlayer ?: return
        if (fpsListener != null || measuredFps > 0f || trailer) return
        val stamps = ArrayList<Long>()
        val listener = androidx.media3.exoplayer.video.VideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
            val ready = synchronized(stamps) {
                if (stamps.size >= 48) return@VideoFrameMetadataListener
                stamps += presentationTimeUs
                stamps.size == 48
            }
            if (ready) handler.post { finishFrameRate(synchronized(stamps) { stamps.toList() }) }
        }
        fpsListener = listener
        exo.setVideoFrameMetadataListener(listener)
    }

    private fun finishFrameRate(stamps: List<Long>) {
        fpsListener?.let { exoPlayer?.clearVideoFrameMetadataListener(it) }
        fpsListener = null
        // The first few frames after a start or seek can come unevenly: skip them, then take the middle gap.
        val gaps = stamps.drop(8).sorted().zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
        val gap = gaps.getOrNull(gaps.size / 2) ?: return
        val raw = 1_000_000f / gap
        val standard = listOf(23.976f, 24f, 25f, 29.97f, 30f, 47.952f, 48f, 50f, 59.94f, 60f)
        val fps = standard.minByOrNull { kotlin.math.abs(it - raw) }?.takeIf { kotlin.math.abs(it - raw) / it < 0.015f } ?: raw
        measuredFps = fps
        AppLog.i("player", "video frame rate measured: ${"%.3f".format(java.util.Locale.US, fps)} fps (the file doesn't say; raw ${"%.3f".format(java.util.Locale.US, raw)})")
        matchFrameRate(fps, "measured")
    }

    /**
     * Settings › TV & Sound › Match frame rate: switches the TV to a refresh rate the video divides
     * into evenly (23.976 → 23.976/47.95 Hz, 25 → 50 Hz, ...) so motion doesn't judder. The TV
     * goes back to its usual mode when the player closes.
     */
    private fun matchFrameRate(fps: Float, how: String) {
        if (frameRateDone || fps <= 0f || trailer || !graph.prefs.matchFrameRate) return
        frameRateDone = true
        AppLog.i("player", "video ${"%.3f".format(java.util.Locale.US, fps)} fps ($how)")
        runCatching {
            @Suppress("DEPRECATION")
            val display = if (Build.VERSION.SDK_INT >= 30) display ?: return else windowManager.defaultDisplay
            val current = display.mode
            fun error(rate: Float): Float {
                val m = Math.round(rate / fps).coerceAtLeast(1)
                return kotlin.math.abs(rate - fps * m) / m
            }
            val best = display.supportedModes
                .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
                .filter { it.refreshRate >= fps - 0.5f && error(it.refreshRate) < 0.02f }
                .sortedWith(compareBy({ error(it.refreshRate) }, { it.refreshRate }))
                .firstOrNull()
            if (best == null) {
                // Nothing divides into it: the TV's usual rate, when it's still on the last source's.
                if (window.attributes.preferredDisplayModeId == 0) return
                AppLog.i("player", "no rate on this TV fits: back from ${current.refreshRate} Hz to its usual one")
            } else {
                if (best.modeId == current.modeId) return
                AppLog.i("player", "switching display ${current.refreshRate} Hz → ${best.refreshRate} Hz")
            }
            window.attributes = window.attributes.apply { preferredDisplayModeId = best?.modeId ?: 0 }
            // Dolby or DTS going out untouched: its output is closed before the link goes down, and opened when it's back.
            if (untouchedNow()) { restartSound("the screen's refresh rate changes"); return }
            // Nothing has played yet: the sound isn't opened until the TV is back, so it opens once, on a link that stays.
            val enc = if (!wasReady) untouchedAtStart() else 0
            if (enc != 0) { restartSound("the screen's refresh rate changes first", enc = enc); return }
            // The picture goes blank for a moment while the TV switches: hold playback until it's back.
            val p = player ?: return
            if (p.playWhenReady) {
                p.pause()
                rateHold = !wasReady
                handler.postDelayed({ rateHold = false; SoundGate.open(); player?.play() }, 2_500)
            }
        }
    }

    // ---------------------------------------------------------------- sound going out untouched

    /** The encoding last sent out untouched on this source, and the format it was (0: none yet); and what goes out now. */
    private var untouched = 0
    private var untouchedMime: String? = null
    private var outNow = 0
    /** When an audio output last came or went. */
    @Volatile private var outputChangedAt = 0L
    /** One go at getting it back per source, so it can't go round in circles. */
    private var soundRetried = false
    private var soundWait: kotlinx.coroutines.Job? = null

    private fun isPcm(enc: Int) = enc == C.ENCODING_PCM_16BIT || enc == C.ENCODING_PCM_FLOAT || enc == C.ENCODING_PCM_24BIT || enc == C.ENCODING_PCM_32BIT
    private fun untouchedNow() = exoPlayer != null && untouched != 0 && outNow == untouched

    /** How the picked track will go out if that's untouched, before its output is opened; 0 when it's decoded here. */
    private fun untouchedAtStart(): Int {
        val exo = exoPlayer ?: return 0
        val mime = switchedTo ?: pickedAudio(exo) ?: return 0
        if (AudioDecoders.pcmOnly || Sound.changesSound || mime in AudioDecoders.avoidDevice || graph.prefs.audioDecoders == "app" && AudioDecoders.ffmpegDecodes(mime)) return 0
        // (Atmos in Dolby Digital+ goes out as ordinary Dolby Digital+: [AudioDecoders.plainEac3].)
        val enc = if (mime == MimeTypes.AUDIO_E_AC3_JOC) C.ENCODING_E_AC3 else MimeTypes.getEncoding(mime, null)
        return if (enc != C.ENCODING_INVALID && !isPcm(enc) && takesNow(enc)) enc else 0
    }

    /** The sound may open now ([SoundGate]), unless the TV is still changing its rate or the track ValFlix picked isn't on yet. */
    private fun openSound(tracks: Tracks) {
        if (tracks.isEmpty || soundWait?.isActive == true || rateHold) return
        val on = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            ?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).sampleMimeType } }
        if (switchedTo != null && on != switchedTo) return
        switchedTo = null
        SoundGate.open()
    }
    /** Paused for the TV's new rate before anything played. */
    private var rateHold = false

    /** What's connected takes [enc] as it is, right now. */
    private fun takesNow(enc: Int): Boolean = runCatching {
        androidx.media3.exoplayer.audio.AudioCapabilities.getCapabilities(this, androidx.media3.common.AudioAttributes.DEFAULT, null).supportsEncoding(enc)
    }.getOrDefault(false)

    /** An output was set up with [enc]. Decoded where it went out untouched before: that's looked at again. */
    private fun soundSetUp(enc: Int) {
        outNow = enc
        val mime = exoPlayer?.audioFormat?.sampleMimeType
        if (!isPcm(enc)) {
            untouched = enc; untouchedMime = mime
            // A speed picked while the sound was decoded (another track, another source) can't go on with this one.
            exoPlayer?.let { if (it.playbackParameters.speed != 1f) { AppLog.i("player", "back to normal speed: the sound goes out untouched"); it.setPlaybackSpeed(1f) } }
            loadPlayback()
            return
        }
        loadPlayback()
        if (untouched == 0 || mime != untouchedMime || soundRetried || soundWait?.isActive == true) return
        // Decoded on purpose: Sound or the speed changes it, or it failed to play untouched.
        if (Sound.changesSound || AudioDecoders.pcmOnly || mime.orEmpty() in AudioDecoders.avoidDevice || (exoPlayer?.playbackParameters?.speed ?: 1f) != 1f) return
        soundRetried = true
        val url = playUrl
        AppLog.w("player", "sound: ${audioEncodingName(untouched)} went out untouched before and is decoded now, looking again in a moment")
        handler.postDelayed({
            val exo = exoPlayer
            if (exo == null || playUrl != url || isPcm(outNow).not() || exo.audioFormat?.sampleMimeType != untouchedMime || Sound.changesSound) return@postDelayed
            if (exo.playbackState != Player.STATE_READY && exo.playbackState != Player.STATE_BUFFERING) return@postDelayed
            if (takesNow(untouched)) restartSound("it can go out untouched again", SoundBack(minMs = 300)) else AppLog.i("player", "sound: what's connected doesn't take it untouched now, so it stays decoded")
        }, 3_000)
    }

    /** Stops the player, waits until what's connected takes the sound untouched again, and carries on from the same spot. */
    private fun restartSound(why: String, wait: SoundBack = SoundBack(), enc: Int = untouched) {
        val exo = exoPlayer ?: return
        val url = playUrl
        val from = System.currentTimeMillis()
        AppLog.i("player", if (wasReady) "sound: ${audioEncodingName(enc)} output closed at ${formatMs(exo.currentPosition)}: $why" else "sound: ${audioEncodingName(enc)} waits to open at ${formatMs(exo.currentPosition)}: $why")
        soundWait?.cancel()
        exo.stop()
        soundWait = scope.launch {
            var said = SoundBack.Now.WAIT
            while (said == SoundBack.Now.WAIT) {
                delay(100)
                val changed = outputChangedAt.let { if (it >= from) it - from else -1L }
                said = wait.look(System.currentTimeMillis() - from, takesNow(enc), changed)
            }
            // Something else started or stopped it meanwhile: that's the one to follow.
            if (isFinishing || isDestroyed || stoppedHere || parked || exoPlayer !== exo || playUrl != url || exo.playbackState != Player.STATE_IDLE) return@launch
            AppLog.i("player", "sound: " + (if (said == SoundBack.Now.READY) "taken untouched again" else "still not taken untouched, starting anyway") + " after ${System.currentTimeMillis() - from} ms")
            lastLoadAt = System.currentTimeMillis()
            // The wait for the TV doesn't count against the copy.
            startWait.reset(); startReads = 0; startBytes = 0L
            soundFailedAt = 0L
            SoundGate.open()
            exo.prepare()
        }
    }

    // ---------------------------------------------------------------- speed & audio sync

    private val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

    private fun loadPlayback() {
        val p = player ?: return
        val speed = p.playbackParameters.speed
        val off = AudioSync.offsetMs
        val sync = if (off == 0) "In sync" else "Sound ${if (off > 0) "later" else "earlier"} by ${kotlin.math.abs(off)} ms"
        // Audio panel, under the tracks.
        // The backup player plays the sound as the file has it: the choice is kept for the normal player.
        val backup = p is MpvPlayer
        osd.audioExtra = SoundMode.entries.mapIndexed { i, m ->
            TrackOption(
                m.label, if (backup && m != SoundMode.ORIGINAL) "Not available in the backup player" else m.detail, -30 - i, 0,
                if (backup) m == SoundMode.ORIGINAL else Sound.mode == m, section = if (i == 0) "Sound" else null, enabled = !backup,
            )
        } + listOf(
            TrackOption("Sound earlier", "−50 ms  ·  $sync", -20, 0, false, section = "Audio sync"),
            TrackOption("Sound later", "+50 ms  ·  $sync", -21, 0, false),
            TrackOption("Reset audio sync", "Only for what's playing now", -22, 0, false),
        )
        // Video panel.
        osd.playback = aspects.mapIndexed { i, (key, label, detail) ->
            TrackOption(label, detail, -40 - i, 0, aspect == key, section = if (i == 0) "Picture" else null)
        } + speeds.mapIndexed { i, sp ->
            // Sound that goes out untouched can't be sped up: only normal speed, and the others say why.
            val fixed = p is ExoPlayer && castTarget == null && untouchedNow()
            TrackOption(
                if (sp == 1f) "Normal speed" else "${sp.toString().removeSuffix(".0")}×",
                if (fixed && sp != 1f) "Not while sound goes straight to your TV or soundbar" else "", -10 - i, 0,
                if (fixed) sp == 1f else kotlin.math.abs(speed - sp) < 0.01f, section = if (i == 0) "Speed" else null, enabled = !fixed || sp == 1f,
            )
        }
    }

    private fun applyPlayback(opt: TrackOption) {
        val p = player ?: return
        if (!opt.enabled) return
        when (val g = opt.groupIndex) {
            in -15..-10 -> p.setPlaybackSpeed(speeds[-10 - g])
            in -32..-30 -> setSound(SoundMode.entries[-30 - g])
            in -44..-40 -> { aspect = aspects[-40 - g].first; AppLog.i("player", "picture: ${aspects[-40 - g].second}"); applyAspect() }
            -20, -21, -22 -> {
                AudioSync.offsetMs = when (g) {
                    -20 -> (AudioSync.offsetMs - 50).coerceAtLeast(-2000)
                    -21 -> (AudioSync.offsetMs + 50).coerceAtMost(2000)
                    else -> 0
                }
                (player as? MpvPlayer)?.syncAudio()
            }
        }
        loadPlayback()
    }

    private val aspects = listOf(
        Triple("fit", "Fit", "Whole picture, black bars if needed"),
        Triple("fill", "Fill", "Fills the screen, trims the edges"),
        Triple("stretch", "Stretch", "Fills the screen, out of shape"),
        Triple("slight", "Slight zoom", "A touch bigger, for thin bars that are part of the video"),
        Triple("zoom", "Zoom", "A third bigger, for boxed-in video"),
    )

    /** The picture choice, for this playback only (like the speed and the audio sync). */
    private var aspect = "fit"

    /** Player › Picture: how the video sits on the screen. */
    private fun applyAspect() {
        val mode = aspect
        view.resizeMode = when (mode) {
            "fill" -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            "stretch" -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        val scale = when (mode) { "zoom" -> 1.333f; "slight" -> 1.05f; else -> 1f }
        view.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_content_frame)?.let { it.scaleX = scale; it.scaleY = scale }
        (player as? MpvPlayer)?.setStretch(mode == "stretch")
    }

    /**
     * Player › Sound. Remembered on this device. The audio output is set up again so the change
     * takes effect (and so Dolby/DTS goes back to passthrough with Original).
     */
    private fun setSound(mode: SoundMode) {
        if (mode == Sound.mode) return
        Sound.mode = mode
        graph.prefs.soundMode = mode.key
        AppLog.i("player", "sound: ${mode.label}")
        val p = player ?: return
        // Turning audio off and back on makes the player pick its decoder and output afresh.
        val params = p.trackSelectionParameters
        p.trackSelectionParameters = params.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        handler.postDelayed({
            val q = player ?: return@postDelayed
            q.trackSelectionParameters = q.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false).build()
        }, 300)
    }

    // ---------------------------------------------------------------- audio & subtitles

    private fun langName(code: String?): String {
        if (code.isNullOrBlank() || code == "und") return ""
        return runCatching { java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale.ENGLISH) }.getOrNull()?.takeIf { it.isNotBlank() } ?: code
    }

    private fun loadTracks() {
        val p = player ?: return
        val audio = mutableListOf<TrackOption>()
        val subs = mutableListOf<TrackOption>()
        val tag = TrackNames.sharedTag(p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_TEXT }
            .flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).label } })
        val few = fewLines(p.currentTracks)
        val textDisabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        var anyText = false
        var pictureSubs = false
        p.currentTracks.groups.forEachIndexed { gi, g ->
            for (ti in 0 until g.length) {
                if (!g.isTrackSupported(ti)) continue
                val f = g.getTrackFormat(ti)
                val lang = langName(f.language)
                when (g.type) {
                    C.TRACK_TYPE_AUDIO -> {
                        val codec = when (f.sampleMimeType) {
                            MimeTypes.AUDIO_AC3 -> "Dolby Digital"
                            MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital+"
                            MimeTypes.AUDIO_TRUEHD -> "TrueHD"
                            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS"
                            MimeTypes.AUDIO_AAC -> "AAC"
                            MimeTypes.AUDIO_OPUS -> "Opus"
                            MimeTypes.AUDIO_FLAC -> "FLAC"
                            else -> ""
                        }
                        val ch = when (f.channelCount) { 1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; Format.NO_VALUE -> ""; else -> "${f.channelCount}ch" }
                        // The track's name in plain English ("Castellano" -> Spain, "Audiodescripción" -> Audio description).
                        val kind = TrackNames.describe(TrackNames.withoutTag(f.label, tag), roleFlags = f.roleFlags)
                        audio += TrackOption(
                            lang.ifBlank { f.label ?: "Track ${audio.size + 1}" },
                            ((if (lang.isNotBlank()) kind.notes else emptyList()) + listOfNotNull(codec.ifBlank { null }, ch.ifBlank { null })).joinToString("  ·  "),
                            gi, ti, g.isTrackSelected(ti),
                        )
                    }
                    C.TRACK_TYPE_TEXT -> {
                        // Forced by the file's flag or by its name in any of the common languages ("Inglés Forzados").
                        val kind = TrackNames.describe(TrackNames.withoutTag(f.label, tag), f.selectionFlags and C.SELECTION_FLAG_FORCED != 0, f.roleFlags)
                        val sel = !textDisabled && g.isTrackSelected(ti)
                        if (sel) {
                            anyText = true
                            pictureSubs = isPicture(f)
                        }
                        subs += TrackOption(
                            lang.ifBlank { f.label ?: "Subtitles ${subs.size + 1}" } + if (kind.forced) " (Forced)" else "",
                            ((if (lang.isNotBlank()) kind.notes else emptyList()) + listOfNotNull(if (!kind.forced && f.id in few) "Likely forced" else null, if (isPicture(f)) "Picture" else "Text")).joinToString("  ·  "),
                            gi, ti, sel,
                        )
                    }
                }
            }
        }
        osd.audio = audio.mapIndexed { i, o -> if (i == 0) o.copy(section = "Track") else o }
        // Last row: look the subtitles up online (not for trailers).
        val search = if (!trailer && tmdbId > 0) listOf(TrackOption("Search subtitles…", "OpenSubtitles", -2, -1, false)) else emptyList()
        // First row: the text size, a press at a time (the panel opens on the track showing, so it's just above).
        val size = TrackOption(
            "Text size: ${SubtitleSize.of(graph.prefs.subtitleSize).label}",
            if (pictureSubs && p is MpvPlayer) "These subtitles are pictures and may keep their own size here" else "Press for the next size",
            SUB_SIZE, -1, false,
        )
        osd.subs = listOf(size, TrackOption("Off", "", -1, -1, !anyText, section = "Track")) +
            TrackNames.numbered(subs, { it.label + "|" + it.detail }) { o, n -> o.copy(label = "${o.label} $n") } + search
        loadPlayback()
    }

    private val clearSeekBubble = Runnable { osd.seekBubble = null }

    /** Phones: double-tap skipping. Jumps straight away and counts up in the bubble ("+30s"). */
    private fun seekTap(dir: Int, taps: Int) {
        val p = player ?: return
        val prev = osd.seekBubble?.takeIf { it.first == dir }?.second ?: 0
        val step = 30 * taps
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        if (!canSeek()) return
        p.seekTo((p.currentPosition + dir * step * 1000L).coerceIn(0L, dur))
        osd.seekBubble = dir to (prev + step)
        handler.removeCallbacks(clearSeekBubble)
        handler.postDelayed(clearSeekBubble, 900)
    }

    /** The list shown in panel [c]: 0 Audio (tracks, then Sound and Audio sync), 1 Subtitles, 2 Video. */
    private fun panelList(c: Int): List<TrackOption> = when (c) { 0 -> osd.audio + osd.audioExtra; 1 -> osd.subs; else -> osd.playback }

    private fun openTracks(c: Int) {
        loadTracks()
        osd.trackColumn = c
        osd.trackRow = panelList(c).indexOfFirst { it.selected }.coerceAtLeast(0)
        osd.tracksOpen = true
        if (c == 1) countLines()
    }

    /** Lines per subtitle track of [countedUrl] (track number -> count), from the file's own statistics. */
    private var lineCounts: Map<Int, Int> = emptyMap()
    private var countedUrl: String? = null

    /** The ids of the subtitle tracks with far fewer lines than another in their language: likely forced. Empty until counted ([countLines]). */
    private fun fewLines(tracks: Tracks): Set<String?> {
        if (player is MpvPlayer || countedUrl != playUrl || lineCounts.isEmpty()) return emptySet()
        fun lines(f: Format): Int? = f.id?.substringAfterLast(':')?.toIntOrNull()?.let { lineCounts[it] }
        return tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { g -> (0 until g.length).map { g.getTrackFormat(it) } }
            .groupBy { it.language }.values.flatMap { l ->
                val most = l.maxOf { lines(it) ?: 0 }
                l.filter { f -> lines(f)?.let { it > 0 && TrackNames.likelyForced(it, most) } == true }
            }.map { it.id }.toSet()
    }

    /** The link whose subtitles you've picked (or turned off) yourself: nothing changes them after that. */
    private var subsPickedFor: String? = null

    /**
     * With two or more subtitles in one language and no way to tell a forced one, asks the file how long each is:
     * for the Subtitles panel, and for the subtitle setting ([pickSubtitles], which goes again once it's known).
     */
    private fun countLines(wait: Long = 0L) {
        val p = player ?: return
        val url = playUrl
        if (p is MpvPlayer || trailer || countedUrl == url) return
        val subs = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { g -> (0 until g.length).map { g.getTrackFormat(it) } }
        if (subs.none { it.containerMimeType == MimeTypes.VIDEO_MATROSKA } || subs.groupBy { it.language }.none { it.value.size > 1 }) return
        countedUrl = url
        lineCounts = emptyMap()
        val headers = buildMap {
            val host = runCatching { android.net.Uri.parse(url).host.orEmpty() }.getOrDefault("")
            if (host.endsWith("easynews.com") && graph.easynews.configured) put("Authorization", graph.easynews.authHeader())
        }
        scope.launch {
            // As playback starts: the video goes first.
            if (wait > 0) kotlinx.coroutines.delay(wait)
            val found = MkvCounts.of(url, intent.getStringExtra("userAgent") ?: Http.USER_AGENT, headers)
            if (playUrl != url) return@launch
            lineCounts = found
            val ids = subs.mapNotNull { f -> f.id?.substringAfterLast(':')?.toIntOrNull()?.let { n -> found[n]?.let { "${f.language ?: "?"} $it" } } }
            AppLog.i("subs", "lines per track: ${ids.take(12).joinToString().ifEmpty { "the file doesn't say" }}")
            player?.let { if (subsPickedFor != url && found.isNotEmpty()) pickSubtitles(it, it.currentTracks, counted = true) }
            if (osd.tracksOpen) loadTracks()
        }
    }

    /** Subtitles drawn as pictures (Blu-ray, DVD, broadcast). The type is in [Format.codecs] once media3 has read them ahead of time. */
    private fun isPicture(f: Format): Boolean = listOf(f.sampleMimeType, f.codecs).any {
        it == MimeTypes.APPLICATION_PGS || it == MimeTypes.APPLICATION_VOBSUB || it == MimeTypes.APPLICATION_DVBSUBS
    }

    private var loggedSub: String? = null

    /** Notes which subtitles are on, and their type, when that changes. */
    private fun logSubtitle(tracks: Tracks) {
        val f = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.firstNotNullOfOrNull { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it) } }
        val now = f?.let { "${it.language ?: "?"} ${it.label?.let { l -> "\"${l.take(60)}\" " }.orEmpty()}${(it.codecs ?: it.sampleMimeType).orEmpty().substringAfter('/')}${if (isPicture(it)) " (picture)" else ""}" }
        if (now == loggedSub) return
        loggedSub = now
        AppLog.i("player", "subtitles on: ${now ?: "none"}")
    }

    private fun switchPanel(c: Int) {
        if (c == osd.trackColumn) return
        osd.trackColumn = c
        osd.trackRow = panelList(c).indexOfFirst { it.selected }.coerceAtLeast(0)
        if (c == 1) countLines()
    }

    private fun selectTrack() {
        val p = player ?: return
        val col = osd.trackColumn
        if (col == 2) { osd.playback.getOrNull(osd.trackRow)?.let { applyPlayback(it) }; return }
        if (col == 0 && osd.trackRow >= osd.audio.size) { osd.audioExtra.getOrNull(osd.trackRow - osd.audio.size)?.let { applyPlayback(it) }; return }
        val opt = (if (col == 0) osd.audio else osd.subs).getOrNull(osd.trackRow) ?: return
        if (col == 1 && opt.groupIndex != SUB_SIZE) subsPickedFor = playUrl
        if (col == 1 && opt.groupIndex == -2) { openSubSearch(); return }
        if (col == 1 && opt.groupIndex == SUB_SIZE) { nextSubtitleSize(); return }
        val b = p.trackSelectionParameters.buildUpon()
        if (col == 1 && opt.groupIndex < 0) {
            b.clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            val group = p.currentTracks.groups.getOrNull(opt.groupIndex) ?: return
            val trackType = if (col == 0) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
            b.setTrackTypeDisabled(trackType, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, opt.trackIndex))
        }
        p.trackSelectionParameters = b.build()
        // The selection flags update once the player has applied it.
        handler.postDelayed({ loadTracks() }, 300)
    }

    private fun tracksKey(code: Int): Boolean {
        val list = panelList(osd.trackColumn)
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> osd.trackRow = (osd.trackRow - 1).coerceAtLeast(0)
            KeyEvent.KEYCODE_DPAD_DOWN -> osd.trackRow = (osd.trackRow + 1).coerceAtMost((list.size - 1).coerceAtLeast(0))
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                switchPanel((osd.trackColumn + if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1).coerceIn(0, 2))
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> selectTrack()
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                osd.tracksOpen = false
                showOsd(Zone.BUTTONS)
                // Back on the button of the panel that was open.
                val b = listOf(OsdButton.AUDIO, OsdButton.SUBS, OsdButton.VIDEO)[osd.trackColumn.coerceIn(0, 2)]
                osd.buttons.indexOf(b).takeIf { it >= 0 }?.let { osd.button = it }
            }
            else -> return false
        }
        return true
    }

    /** The movie file of a full Blu-ray disc copy ([BluRay]), by the link or the file picked on the debrid. */
    private fun discFile(url: String): Boolean =
        !trailer && (BluRay.isDiscFile(url) || BluRay.isDiscFile(com.adamsbuilds.valflix.debrid.FilePick.lastPicked))

    /** The pieces of the movie when the disc has it split over several files, for the link they go with. */
    private var discPieces: Pair<String, List<DiscParts.Part>> = "" to emptyList()
    private fun piecesOf(url: String): List<DiscParts.Part> {
        if (discPieces.first != url) discPieces = url to if (discFile(url)) DiscParts.parts else emptyList()
        return discPieces.second
    }

    /** A disc's split movie as one, from start to finish (null: it's in one file). */
    private fun joinedDisc(url: String, item: MediaItem): androidx.media3.exoplayer.source.MediaSource? {
        val pieces = piecesOf(url).takeIf { it.size > 1 } ?: return null
        val each = DefaultMediaSourceFactory(BluRay.Factory(dataSourceFor(url)), extractors(url)).setLoadErrorHandlingPolicy(ConnectPolicy()).setSubtitleParserFactory(SafeSubtitleParserFactory())
        return androidx.media3.exoplayer.source.ConcatenatingMediaSource2.Builder().setMediaItem(item)
            .apply { pieces.forEach { add(each.createMediaSource(MediaItem.fromUri(it.url)), it.ms) } }.build()
    }

    private fun extractors(url: String) = if (discFile(url)) DolbyVision.Extractors(BluRay.Extractors(), BluRay::named) else DolbyVision.Extractors()

    /** How a link is fetched: ValFlix's connection, plus the Easynews sign-in for Easynews files. */
    private fun dataSourceFor(url: String): OkHttpDataSource.Factory = OkHttpDataSource.Factory(okhttp3.Call.Factory { (if (easynewsFile(url) != null) easynewsLine() else ownLine ?: Http.client).newCall(it) })
        .setTransferListener(counting)
        .setUserAgent(intent.getStringExtra("userAgent") ?: Http.USER_AGENT)
        .apply {
            // Easynews files that didn't redirect elsewhere still need the account's sign-in.
            val host = runCatching { android.net.Uri.parse(url).host.orEmpty() }.getOrDefault("")
            if (host.endsWith("easynews.com") && graph.easynews.configured) {
                setDefaultRequestProperties(mapOf("Authorization" to graph.easynews.authHeader()))
            }
        }

    /** The file's own address at Easynews, which leads to a fresh link each time, when [url] is such a link; else null. */
    private fun easynewsFile(url: String): String? {
        if (runCatching { android.net.Uri.parse(url).host.orEmpty() }.getOrDefault("").endsWith("easynews.com").not() || !graph.easynews.configured) return null
        return PlaybackSession.sources.firstOrNull { it.key == PlaybackSession.playingHash && it.kind == com.adamsbuilds.valflix.scrape.SourceKind.EASYNEWS }?.link
    }

    /**
     * For Easynews files: a link its server refuses, or went quiet on, is swapped for a fresh one on the spot, which can
     * lead to another server. Once for each request.
     */
    private fun easynewsLine(): okhttp3.OkHttpClient {
        val base = ownLine ?: Http.client
        easyLine?.takeIf { it.first === base }?.let { return it.second }
        val made = base.newBuilder().addInterceptor { chain ->
            val req = chain.request()
            val file = easynewsFile(req.url.toString())
            fun fresh() = chain.proceed(req.newBuilder().url(file!!).header("Authorization", graph.easynews.authHeader()).build())
            // (Connecting again after a quiet spell: not the same link.)
            if (file != null && ownLine != null) return@addInterceptor fresh()
            val r = chain.proceed(req)
            if (file == null || r.code != 403 && r.code != 404 && r.code != 410 && r.code < 500) return@addInterceptor r
            AppLog.w("player", "Easynews: HTTP ${r.code} on ${req.url.host}, getting a fresh link")
            r.close()
            fresh().also { AppLog.i("player", "Easynews: the fresh link is on ${it.request.url.host} (HTTP ${it.code})") }
        }.build()
        easyLine = base to made
        return made
    }
    @Volatile private var easyLine: Pair<okhttp3.OkHttpClient, okhttp3.OkHttpClient>? = null

    /** OK on the loading page: back to the source list, with Autoplay stopped there (not a failure, not Back). */
    private fun chooseSourceWhileLoading() {
        AppLog.i("player", "loading page: OK, back to the source list")
        PlaybackSession.wantsList = true
        osd.loading = null
        finish()
    }

    /** Back out of the player (not a failure): with Autoplay the sources list is skipped on the way out. */
    private fun closeByBack() {
        PlaybackSession.closedByBack = true
        finish()
    }

    // ---------------------------------------------------------------- sources

    /**
     * A source's line in the player's sources list. The one playing names the debrid it's actually
     * coming from ("playing via TorBox"); the others list every debrid that has it ready.
     */
    private fun sourceDetail(src: com.adamsbuilds.valflix.scrape.Source, playing: Boolean = false): String {
        val names = PlaybackSession.debridNames
        val via = when {
            src.directUrl != null -> src.provider
            playing && playingVia != null -> "playing via $playingVia"
            src.cachedOn.isNotEmpty() -> src.cachedOn.joinToString(" / ") { names[it] ?: it.uppercase() }
            else -> src.provider
        }
        val size = if (src.sizeGb > 0) (if (src.packGb > 0) "%.2f GB (pack %.2f GB)".format(src.sizeGb, src.packGb) else "%.1f GB".format(src.sizeGb)) else null
        return listOfNotNull(src.quality, size, src.tags.take(4).joinToString(" ").ifBlank { null }, via).joinToString("  ·  ")
    }

    private fun openSources() {
        val list = PlaybackSession.sources
        if (list.isEmpty()) return
        val playing = PlaybackSession.playingHash
        osd.srcList = list.map { com.adamsbuilds.valflix.player.SourceOption(it.name, sourceDetail(it, it.key == playing), it.key == playing) }
        osd.srcIndex = list.indexOfFirst { it.key == playing }.coerceAtLeast(0)
        osd.srcBusy = -1
        osd.sourcesOpen = true
    }

    private fun sourcesKey(code: Int): Boolean {
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> osd.srcIndex = (osd.srcIndex - 1).coerceAtLeast(0)
            KeyEvent.KEYCODE_DPAD_DOWN -> osd.srcIndex = (osd.srcIndex + 1).coerceAtMost((osd.srcList.size - 1).coerceAtLeast(0))
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> switchSource(osd.srcIndex)
            // Nothing's loaded behind it when the last copy stopped working: Back leaves.
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> if (stoppedHere) closeByBack() else { osd.sourcesOpen = false; showOsd(Zone.BUTTONS) }
            else -> return false
        }
        return true
    }

    /** The source playing before a switch, kept until the new one starts. */
    private class SwitchBack(
        val url: String,
        val hash: String?,
        val pos: Long,
        val cleanup: List<Pair<String, suspend () -> Unit>>,
        val to: com.adamsbuilds.valflix.scrape.Source,
        val via: String?,
        /** The old one had stopped too, so it isn't gone back to. */
        val dead: Boolean,
    )

    /** When the picked source was swapped in. */
    private var switchAt = 0L

    /** Gets the chosen source's link and swaps it in, carrying on from the same point. */
    private fun switchSource(i: Int) {
        val src = PlaybackSession.sources.getOrNull(i) ?: return
        val q = PlaybackSession.query ?: return
        if (src.key == PlaybackSession.playingHash) { osd.sourcesOpen = false; return }
        // Waiting for your own server to come back: another pick ends the wait.
        if (serverWait) { recoverJob?.cancel(); serverWait = false; recovering = false }
        if (osd.srcBusy >= 0 || switchBack != null || recovering) return
        osd.srcBusy = i
        // Offcloud items made for the source playing now stay until the new one has started.
        val before = com.adamsbuilds.valflix.debrid.PlaybackCleanup.take()
        scope.launch {
            val r = graph.sources.resolve(src, q)
            osd.srcBusy = -1
            val exo = player
            if (exo == null || r == null) {
                com.adamsbuilds.valflix.debrid.PlaybackCleanup.restore(before)
                if (exo != null) Toast.makeText(this@PlayerActivity, (if (src.server != null) graph.servers.lastRefusal else null) ?: "That source wouldn't play. Pick another.", Toast.LENGTH_LONG).show()
                return@launch
            }
            // One that stopped (or never got going) can't say where it was: the last point known can.
            val pos = if (lastDur > 0 && (stoppedHere || !wasReady)) lastPos else exo.currentPosition
            saveProgress()
            AppLog.i("player", "switching source to ${src.name.take(80)} at ${formatMs(pos)}")
            // The one playing now had stopped (failed, or stuck with nothing coming in): if the new
            // one won't play either, there's nothing to go back to.
            val oldDead = stoppedHere || exo.playerError != null || startedUrl != playUrl ||
                (exo.playbackState == Player.STATE_BUFFERING && stallSince > 0L && System.currentTimeMillis() - stallSince > 10_000)
            switchBack = SwitchBack(playUrl, PlaybackSession.playingHash, pos, before, src, playingVia, oldDead)
            switchAt = System.currentTimeMillis()
            playingVia = r.second
            PlaybackSession.playingHash = src.key
            // You chose this one: if it stops working too, the next is yours to choose as well.
            PlaybackSession.auto = false
            osd.sourcesOpen = false
            loadUrl(if (exo is MpvPlayer) backToNormal(exo, r.first) else exo, r.first, pos, fresh = true)
        }
    }

    /**
     * For the log only: when a video server can't be reached, whether other sites can, which tells
     * a server (or the route to it) that's down apart from the TV having no internet.
     */
    private fun checkInternet(host: String?) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val t0 = System.currentTimeMillis()
            val ok = runCatching {
                val req = okhttp3.Request.Builder().url("https://www.google.com/generate_204").head().build()
                Http.client.newCall(req).execute().use { it.code in 200..399 }
            }.getOrDefault(false)
            val ms = System.currentTimeMillis() - t0
            if (ok) AppLog.w("player", "$host can't be reached, but other sites answer ($ms ms): the server, or the route to it from this device, is down")
            else AppLog.w("player", "$host can't be reached, and other sites don't answer either: this device looks offline")
        }
    }

    /** The picked source started: forget the old one (and remove what was made just for it). */
    private fun switched(b: SwitchBack) {
        switchBack = null
        com.adamsbuilds.valflix.debrid.PlaybackCleanup.run(b.cleanup)
        PlaybackSession.rememberKey?.let { graph.prefs.set(it, com.adamsbuilds.valflix.scrape.SavedSource.write(b.to)) }
        Toast.makeText(this, "Switched source", Toast.LENGTH_SHORT).show()
    }

    /** The picked source wouldn't play: go back to the one that was playing, at the same point. */
    private fun revertSwitch(why: String): Boolean {
        val b = switchBack ?: return false
        val exo = player ?: return false
        switchBack = null
        // It's dropped from the Sources list, and anything made just for it is removed.
        PlaybackSession.sources = PlaybackSession.sources.filter { it.key != b.to.key }
        com.adamsbuilds.valflix.debrid.PlaybackCleanup.run(com.adamsbuilds.valflix.debrid.PlaybackCleanup.take())
        com.adamsbuilds.valflix.debrid.PlaybackCleanup.restore(b.cleanup)
        playingVia = b.via
        if (b.dead) {
            // The old one had stopped as well: stay put, at the same point, and offer the list again
            // (the old one included, in case its server is back).
            AppLog.w("player", "switched source didn't play ($why); the previous one had stopped too, so Sources is shown again")
            if (offerSources("That source wouldn't play either. Pick another.", b.pos)) return true
            Toast.makeText(this, "That source wouldn't play either, and there are no others.", Toast.LENGTH_LONG).show()
            finish()
            return true
        }
        PlaybackSession.playingHash = b.hash
        AppLog.w("player", "switched source didn't play ($why), going back to the previous one")
        loadUrl(exo, b.url, b.pos, fresh = true)
        Toast.makeText(this, "That source wouldn't play, so you're back on the one you were watching.", Toast.LENGTH_LONG).show()
        return true
    }

    /**
     * The copy that was playing stopped, and trying it again didn't help. Your place is saved and sent to your accounts
     * right away. Then, if Autoplay started it, the next copy it would pick carries on from the same point (up to
     * [MOVES] in a row); if you picked it, Sources opens for you to choose. False when nothing had played yet, or
     * there's no other copy.
     */
    private fun copyDied(why: String): Boolean {
        if (trailer || lastDur <= 0 || castTarget != null || isFinishing) return false
        val hash = PlaybackSession.playingHash
        AppLog.w("player", "this copy stopped for good at ${formatMs(lastPos)} ($why)" + if (PlaybackSession.auto) ", moving on" else "")
        hash?.let { deadCopies += it }
        movingTo = null
        wasReady = false
        reportNow()
        checkOut()
        // (Not when a server ended it on purpose: what happens next is up to you.)
        if (PlaybackSession.auto && moves < MOVES && graph.servers.ended(playUrl) == null) { nextCopy(hash); return true }
        return offerSources(stoppedWords(hash), lastPos)
    }

    private fun stoppedWords(hash: String?): String = PlaybackSession.sources.firstOrNull { it.key == hash }?.server?.let { ref ->
        val said = graph.servers.ended(playUrl)
        "${graph.servers.nameOf(ref)} stopped sending this video" + (if (said.isNullOrBlank()) "" else " ($said)") + ". Your place is saved, so pick a copy to carry on."
    } ?: "This copy stopped working. Your place is saved, so pick another to carry on."

    /** The next copy Autoplay would pick, from the same point. */
    private fun nextCopy(after: String?) {
        val q = PlaybackSession.query
        recovering = true
        player?.let { if (it is ExoPlayer) it.stop() else it.pause() }
        osd.buffering = true
        Toast.makeText(this, "This copy stopped working. Trying the next one…", Toast.LENGTH_LONG).show()
        scope.launch {
            val engine = graph.sources
            val left = if (q == null) emptyList() else engine.autoplayOrder(PlaybackSession.sources.map { engine.withSizes(it, q) }, q).filter { it.key !in deadCopies }
            for (src in left) {
                if (q == null || moves >= MOVES) break
                val max = engine.sizeToCheck(src, q)
                val r = engine.resolve(if (max > 0) src.copy(maxGb = max) else src, q)
                if (r == null) {
                    deadCopies += src.key
                    // Only over your size limit: nothing failed.
                    if (!(max > 0 && com.adamsbuilds.valflix.debrid.FilePick.overLimit)) moves++
                    continue
                }
                moves++
                val p = player ?: return@launch
                PlaybackSession.playingHash = src.key
                playingVia = r.second
                movingTo = src
                switchAt = System.currentTimeMillis()
                recoveries = 0
                recovering = false
                // Home was pressed meanwhile: it waits, paused.
                if (away) stayPaused = true
                loadUrl(if (p is MpvPlayer) backToNormal(p, r.first) else p, r.first, lastPos, fresh = true)
                return@launch
            }
            recovering = false
            if (!offerSources(if (moves > 0) "The next ones wouldn't play either. Your place is saved, so pick one to carry on." else stoppedWords(after), lastPos)) {
                Toast.makeText(this@PlayerActivity, "This copy stopped working, and there are no others to try. Your place is saved.", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    /** Sources, over a player with nothing loaded: what's picked there carries on from [pos]. False when there's nothing to pick. */
    private fun offerSources(words: String, pos: Long): Boolean {
        val exo = player ?: return false
        if (PlaybackSession.sources.isEmpty() || PlaybackSession.query == null) return false
        val was = PlaybackSession.sources.indexOfFirst { it.key == PlaybackSession.playingHash }
        // None is playing, so the last one can be picked again too, in case its server is back.
        PlaybackSession.playingHash = null
        stoppedHere = true
        movingTo = null
        if (exo is ExoPlayer) { exo.stop(); exo.seekTo(pos) } else exo.pause()
        osd.loading = null
        osd.nextCard = null
        openSources()
        osd.srcIndex = (was + 1).coerceIn(0, osd.srcList.size - 1)
        showOsd()
        osd.buffering = false
        Toast.makeText(this, words, Toast.LENGTH_LONG).show()
        return true
    }

    /** The end of the line for a link: another copy if this had been playing, else back to the source page. */
    private fun giveUp(why: String) {
        if (copyDied(why)) return
        PlaybackEvents.lastFailedUrl = playUrl
        Toast.makeText(this, "Playback failed ($why). Try another source or an external player.", Toast.LENGTH_LONG).show()
        finish()
    }

    /** Set once the current source has been retried through another debrid after failing to start. */
    private var startRetried = false

    /**
     * A debrid's link that's refused before anything plays (HTTP 416, 404, 403, or its server can't
     * be reached) when the torrent is cached on another linked debrid too: tries it once through
     * that one, from the start. A row pinned to one debrid (a debrid filter) isn't moved.
     */
    private fun startElsewhere(error: PlaybackException): Boolean {
        if (startRetried) return false
        val code = error.errorCode
        val dead = code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
            code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
            code == PlaybackException.ERROR_CODE_IO_NO_PERMISSION || ConnectPolicy.isConnectFailure(error)
        if (!dead) return false
        val src = PlaybackSession.sources.firstOrNull { it.key == PlaybackSession.playingHash } ?: return false
        if (src.isDirect || src.pinned != null || src.cachedOn.size < 2) return false
        val q = PlaybackSession.query ?: return false
        val failedVia = playingVia ?: return false
        startRetried = true
        AppLog.w("player", "$failedVia's link failed before playing (${error.errorCodeName}): trying the same source through another debrid")
        Toast.makeText(this, "$failedVia couldn't play it. Trying another debrid…", Toast.LENGTH_SHORT).show()
        osd.buffering = true
        scope.launch {
            val r = graph.sources.resolve(src, q, avoid = failedVia)
            val p = player
            if (r == null || r.second == failedVia || p == null) {
                giveUp(error.errorCodeName)
                return@launch
            }
            playingVia = r.second
            // Where it was going to start: the last copy's point, or the resume point.
            loadUrl(p, r.first, if (lastDur > 0) lastPos else p.currentPosition, fresh = false)
        }
        return true
    }

    /**
     * After the connection drops mid-play: first just reconnect, then get a fresh link for the same
     * source. Two tries; after a minute of smooth playback it gets two tries again. When the server
     * couldn't be connected to at all, reconnecting to it is skipped, and the fresh link comes from
     * another linked service the file is cached on, if there is one.
     */
    private fun recover(error: PlaybackException): Boolean {
        if (recovering) return true
        val code = error.errorCode
        if (code !in 2000..2999) return false // network/file errors only, not decoding ones
        val exo = player ?: return false
        val pos = exo.currentPosition
        val onServer = PlaybackSession.sources.firstOrNull { it.key == PlaybackSession.playingHash }?.server
        // The server ended this play itself, and says so: that's its owner's choice, so it isn't started again behind their back.
        if (onServer != null && graph.servers.ended(playUrl) != null) return false
        // An expired or refused link won't come back by reconnecting: go straight to a fresh one.
        val unreachable = ConnectPolicy.isConnectFailure(error)
        val deadLink = code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
            code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
            code == PlaybackException.ERROR_CODE_IO_NO_PERMISSION || unreachable
        val attempt = if (deadLink) maxOf(recoveries, 1) else recoveries
        if (attempt >= 2) return false
        recoveries = attempt + 1
        recoveredAt = System.currentTimeMillis()
        if (attempt == 0) {
            AppLog.w("player", "reconnecting at ${formatMs(pos)} after ${error.errorCodeName}")
            Toast.makeText(this, "Connection dropped. Reconnecting…", Toast.LENGTH_SHORT).show()
            val play = !stayPaused
            exo.prepare()
            exo.playWhenReady = play
            return true
        }
        val src = PlaybackSession.sources.firstOrNull { it.key == PlaybackSession.playingHash } ?: return false
        val q = PlaybackSession.query ?: return false
        AppLog.w("player", "getting a fresh link at ${formatMs(pos)} after ${error.errorCodeName}")
        Toast.makeText(this, "Getting a fresh link…", Toast.LENGTH_SHORT).show()
        recovering = true
        osd.buffering = true
        val avoid = playingVia.takeIf { unreachable }
        recoverJob = scope.launch {
            var r = graph.sources.resolve(src, q, avoid = avoid)
            // Your own server is one place, and often back in a moment: asked again for a minute or two.
            if (r == null && onServer != null) for (wait in SERVER_WAITS) {
                if (!graph.servers.maybeLater) break
                serverWait = true
                AppLog.i("player", "asking the server again in $wait s")
                if (wait == SERVER_WAITS.first()) Toast.makeText(this@PlayerActivity, "${graph.servers.nameOf(onServer)} isn't answering. Trying again…", Toast.LENGTH_LONG).show()
                kotlinx.coroutines.delay(wait * 1000L)
                r = graph.sources.resolve(src, q)
                if (r != null) break
            }
            serverWait = false
            recovering = false
            if (r != null) playingVia = r.second
            if (away) stayPaused = true
            val p = player ?: return@launch
            if (r == null) {
                giveUp(error.errorCodeName)
                return@launch
            }
            loadUrl(p, r.first, pos, fresh = false)
        }
        return true
    }

    /**
     * Audio that fails mid-play gets two more tries on the same file, from the same point: first
     * ValFlix's FFmpeg decoder in place of the TV's for that format, then plain PCM with no
     * passthrough. Only after that does the source count as failed.
     */
    private fun recoverAudio(error: PlaybackException): Boolean {
        if (trailer) return false
        if (player is MpvPlayer) return false
        val mime = AudioDecoders.failedAudio(error, exoPlayer?.let { it.audioFormat?.sampleMimeType ?: pickedAudio(it) }) ?: return false
        return nextSound(mime, error.errorCodeName)
    }

    /** The name of the copy that's playing. */
    private fun nowName(): String = PlaybackSession.sources.firstOrNull { it.key == PlaybackSession.playingHash }?.name.orEmpty()

    /** What's connected and what it takes, in words: packed TrueHD is remembered for that ([AudioDecoders.packTrueHd]). */
    private var soundTakes = ""
    /** Packed didn't work out: the next ways get their turn. Always false, so the list goes on. */
    private fun notPacked(): Boolean {
        AudioDecoders.packTrueHd = false
        refusedPacked = true
        graph.prefs.remove(PACKED)
        val worked = packedMoves >= PACKED_WORKS
        AppLog.w("player", if (worked) "TrueHD packed in ValFlix played, then stopped" else "TrueHD packed in ValFlix didn't play either")
        if (!worked) rememberNoTrueHd()
        return false
    }

    /** TrueHD can't be sent out with what's connected now: remembered, and its Atmos track or ValFlix's decoder is used from the start. */
    private var noTrueHd = false
    /** The format of the track ValFlix picked instead of the player's own choice: that lands a moment later. */
    private var switchedTo: String? = null
    /** What the equipment takes untouched ([SoundSystem.takes]), less TrueHD once it's known not to get there. */
    private fun takesUntouched(): Set<String> = if (Sound.changesSound) emptySet() else if (noTrueHd) SoundSystem.takes - "truehd" else SoundSystem.takes
    private fun rememberNoTrueHd() {
        if (soundTakes.isBlank()) return
        graph.prefs.set(NO_TRUEHD, AudioDecoders.noTrueHdNote(soundTakes, System.currentTimeMillis()))
        AppLog.i("player", "sound: TrueHD is left out here from now on, until something else is connected or two weeks pass")
    }
    private fun skipTrueHd() {
        switchedTo = null
        noTrueHd = !trailer && AudioDecoders.noTrueHd(graph.prefs.str(NO_TRUEHD), soundTakes, System.currentTimeMillis())
        if (!noTrueHd) return
        AudioDecoders.packTrueHd = false
        if (graph.prefs.audioDecoders != "device_only" && AudioDecoders.ffmpegDecodes(MimeTypes.AUDIO_TRUEHD)) AudioDecoders.avoidDevice += MimeTypes.AUDIO_TRUEHD
    }

    /** Where packed TrueHD had got to, since when, and how many times it was seen to move on (four looks a second). */
    private var packedPos = -1L
    private var packedSince = 0L
    private var packedMoves = 0
    /** Packed TrueHD can open and then never move, with no error for 10 s: after 3 it's the next way's turn. */
    private fun packedStuck(p: ExoPlayer, now: Long): Boolean {
        if (trailer || !AudioDecoders.packedNow || !p.isPlaying) { packedSince = 0L; return false }
        val at = p.currentPosition
        if (packedSince == 0L || at != packedPos) {
            if (packedSince != 0L) packedMoves++
            packedPos = at; packedSince = now
            return false
        }
        if (now - packedSince < 3_000) return false
        packedSince = 0L
        return nextSound(MimeTypes.AUDIO_TRUEHD, "packed by ValFlix, and it isn't moving")
    }

    /** The format of the audio track that's picked, known even when its sound never started. */
    private fun pickedAudio(p: Player): String? = p.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
        ?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).sampleMimeType } }

    /** The next way of playing the sound ([recoverAudio]), from the same point. False when there's none left. */
    private fun nextSound(failed: String, why: String): Boolean {
        val exo = player ?: return false
        // (Packed TrueHD is PCM as far as the player knows.)
        val mime = if (AudioDecoders.packedNow && failed == MimeTypes.AUDIO_RAW) MimeTypes.AUDIO_TRUEHD else failed
        val pos = exo.currentPosition
        val name = mime.substringAfter('/').ifBlank { "audio" }
        // TrueHD: first see which ways of sending it out do open, so no time goes on ones that don't.
        val intact = !AudioDecoders.pcmOnly && mime !in AudioDecoders.avoidDevice
        if (mime == MimeTypes.AUDIO_TRUEHD && intact && !AudioDecoders.packTrueHd && TrueHdCheck.due) {
            soundFailedAt = 0L
            startWait.reset(); startReads = 0; startBytes = 0L
            // The output has to be free for it.
            if (exo.playbackState != Player.STATE_IDLE) exo.stop()
            scope.launch {
                val check = CoroutineScope(Dispatchers.IO).launch { TrueHdCheck.run() }
                kotlinx.coroutines.withTimeoutOrNull(3_000) { check.join() }
                if (isFinishing || player !== exo) return@launch
                if (!nextSound(mime, why)) { exo.prepare(); exo.playWhenReady = true }
            }
            return true
        }
        // First the ways that keep it untouched: packed by ValFlix, a smaller buffer, then the file's Dolby Digital+ Atmos track.
        val kept = when {
            mime == MimeTypes.AUDIO_TRUEHD && intact && !AudioDecoders.packTrueHd && !refusedPacked && TrueHdCheck.packedOpens == true -> {
                AudioDecoders.packTrueHd = true
                packedMoves = 0
                graph.prefs.set(PACKED, soundTakes)
                AppLog.w("player", "audio ($name) turned down ($why): packing it in ValFlix at ${formatMs(pos)}")
                true
            }
            mime == MimeTypes.AUDIO_TRUEHD && AudioDecoders.packTrueHd && notPacked() -> false
            AudioDecoders.bigBuffer(mime) && !AudioDecoders.smallBuffer && intact && !(mime == MimeTypes.AUDIO_TRUEHD && (refusedPacked || TrueHdCheck.smallOpens == false)) -> {
                AudioDecoders.smallBuffer = true
                AppLog.w("player", "audio ($name) turned down ($why): trying it with a smaller buffer at ${formatMs(pos)}")
                true
            }
            mime == MimeTypes.AUDIO_TRUEHD && mime !in AudioDecoders.avoidDevice && playAtmosInstead(exo) -> {
                AppLog.w("player", "audio ($name) turned down ($why): the file's Dolby Digital+ Atmos track instead at ${formatMs(pos)}")
                Toast.makeText(this, "TrueHD wouldn't play, so this is the Dolby Digital+ Atmos track", Toast.LENGTH_LONG).show()
                true
            }
            else -> false
        }
        // Neither as it is nor packed even opens: no use trying again on the next film.
        if (mime == MimeTypes.AUDIO_TRUEHD && intact && !noTrueHd && TrueHdCheck.packedOpens == false && TrueHdCheck.smallOpens == false) rememberNoTrueHd()
        if (!kept) when {
            audioStep == 0 && mime.isNotBlank() && mime !in AudioDecoders.avoidDevice &&
                graph.prefs.audioDecoders != "device_only" && AudioDecoders.ffmpegDecodes(mime) -> {
                AudioDecoders.avoidDevice += mime
                AppLog.w("player", "audio ($name) failed on the TV's decoder ($why): using ValFlix's decoder at ${formatMs(pos)}")
            }
            !AudioDecoders.pcmOnly -> {
                AudioDecoders.pcmOnly = true
                if (mime.isNotBlank() && graph.prefs.audioDecoders != "device_only" && AudioDecoders.ffmpegDecodes(mime)) AudioDecoders.avoidDevice += mime
                AppLog.w("player", "audio ($name) failed again ($why): passthrough off, plain PCM at ${formatMs(pos)}")
            }
            else -> return false
        }
        if (!kept) {
            audioStep++
            Toast.makeText(this, "Audio problem. Trying another audio decoder…", Toast.LENGTH_SHORT).show()
        }
        // Handled: what opens next gets its own time, not what's left of this one's.
        soundFailedAt = 0L
        startWait.reset(); startReads = 0; startBytes = 0L
        // Still waiting, not failed: it has to stop first to start over (it keeps its place).
        if (exo.playbackState != Player.STATE_IDLE) exo.stop()
        exo.prepare()
        exo.playWhenReady = true
        return true
    }

    /** Switches from TrueHD to the file's Dolby Digital+ Atmos track in the same language. False without one, or with Atmos off the table. */
    private fun playAtmosInstead(exo: Player): Boolean {
        if (AudioDecoders.pcmOnly || Sound.changesSound) return false
        val all = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it } }
        val playing = all.firstOrNull { (g, i) -> g.isTrackSelected(i) }?.let { (g, i) -> g.getTrackFormat(i) } ?: return false
        if (playing.sampleMimeType != MimeTypes.AUDIO_TRUEHD) return false
        val pool = all.filter { (g, i) -> !trackKind(g, i).sideAudio }
        val (g, i) = AudioDecoders.atmosInstead(playing, pool.map { (g, i) -> g.getTrackFormat(i) })?.let { pool[it] } ?: return false
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
        return true
    }

    /** The TV's video decoder couldn't start or keep decoding this file. */
    private fun videoDecoderFailed(error: PlaybackException): Boolean {
        val ex = error as? androidx.media3.exoplayer.ExoPlaybackException ?: return false
        val f = ex.rendererFormat ?: return false
        val mime = f.sampleMimeType ?: return false
        // 4K AV1 is skipped, not handed over: mpv would decode it on the CPU too, far too slowly.
        if (Codecs.av1TooHeavy(f)) return false
        return MimeTypes.isVideo(mime) && error.errorCode in 4001..4005
    }

    /**
     * Autoplay picked this copy and it turned out to need the backup player, or not to be in your language: back to
     * Autoplay for another, before anything has played. False when it's the best there is, or you picked it.
     */
    private fun passOver(kind: String, why: String): Boolean {
        if (!PlaybackSession.canPass || !autoplay || trailer || playUrl != firstUrl || startedUrl == playUrl || castTarget != null || isFinishing) return false
        PlaybackSession.canPass = false
        val key = PlaybackSession.playingHash ?: return false
        AppLog.i("player", "autoplay: passing this copy over for another, it $why")
        PassOver.add(graph.prefs, key, kind)
        osd.notice = null
        exoPlayer?.playWhenReady = false
        PlaybackEvents.lastFailedUrl = playUrl
        PlaybackEvents.passedUrl = playUrl
        finish()
        return true
    }

    /** Set once the backup player has taken over, so it's only tried once per play. */
    private var usedMpv = false

    /**
     * Hands the current link to the backup player (mpv) from the same point: for video the TV can't
     * decode. False when it isn't available, is switched off, or already took over.
     */
    private fun switchToMpv(why: String, announce: Boolean = true): Boolean {
        if (trailer || usedMpv || player is MpvPlayer || !MpvPlayer.available) return false
        if (passOver(PassOver.BACKUP, "needs the backup player: $why")) return true
        if (graph.prefs.playerEngine == "exo_only") return false
        val old = exoPlayer ?: return false
        val pos = old.currentPosition.coerceAtLeast(0)
        val item = old.currentMediaItem ?: MediaItem.fromUri(playUrl)
        val headers = buildMap {
            val host = runCatching { android.net.Uri.parse(playUrl).host.orEmpty() }.getOrDefault("")
            if (host.endsWith("easynews.com") && graph.easynews.configured) put("Authorization", graph.easynews.authHeader())
        }
        val mpv = runCatching { MpvPlayer(this, intent.getStringExtra("userAgent") ?: Http.USER_AGENT, headers) }
            .onFailure { AppLog.e("player", "backup player didn't start: ${it.message}") }
            .getOrNull() ?: return false
        usedMpv = true
        mpv.disc = discFile(playUrl)
        cues = emptyList()
        AppLog.i("player", "switching to the backup player (mpv) at ${formatMs(pos)}: $why")
        old.removeListener(playerListener)
        old.release()
        player = mpv
        mpv.addListener(playerListener)
        // Same audio/subtitle preferences as before.
        mpv.trackSelectionParameters = old.trackSelectionParameters
        view.player = mpv
        mpv.setStretch(aspect == "stretch")
        mpv.setSubtitleScale(SubtitleSize.of(graph.prefs.subtitleSize).scale)
        // mpv draws straight onto the surface: no black cover over it while it starts.
        view.setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
        videoFailed = false
        languageChecked = false
        warnedAudio = false
        loadedSub = null
        pendingSubLabel = null
        mpv.playWhenReady = true
        mpv.load(piecesOf(playUrl).takeIf { it.size > 1 }?.let(DiscParts::joined) ?: playUrl, pos, item)
        if (announce) Toast.makeText(this, "This TV can't play this video itself. Using the backup player.", Toast.LENGTH_LONG).show()
        return true
    }

    /** Plays [url] from [pos]. [fresh]: another file, so its audio/subtitles are picked again. */
    private fun loadUrl(exo: Player, url: String, pos: Long, fresh: Boolean) {
        // Another file gets its own try through another debrid.
        if (fresh) startRetried = false
        stoppedHere = false
        if (playUrl != url) checkOut()
        audioInits = 0
        firstReadyAt = 0L
        lastLoadAt = System.currentTimeMillis()
        if (fresh && playUrl.isNotEmpty() && playUrl != url) logFrames("leaving that source")
        if (fresh && playUrl != url) {
            fpsListener?.let { exo.let { e -> (e as? ExoPlayer)?.clearVideoFrameMetadataListener(it) } }
            fpsListener = null
            measuredFps = 0f
            // A different source can have a different frame rate (50 fps WEB vs 23.976 Blu-ray):
            // with Match frame rate on, the screen is matched again to the new one.
            if (playUrl.isNotEmpty()) frameRateDone = false
        }
        if (playUrl != url) ownLine = null
        playUrl = url
        // Downloaded subtitles belonged to the last file.
        wasReady = false
        startWait.reset(); startReads = 0; startBytes = 0L
        soundFailedAt = 0L
        DolbyVision.converted = null
        FileRate.fps = 0f
        if (trailer) SoundGate.open() else SoundGate.shut()
        loadedSub = null
        pendingSubLabel = null
        soundWait?.cancel()
        if (fresh) {
            untouched = 0
            untouchedMime = null
            soundRetried = false
            AudioDecoders.reset(graph.prefs.audioDecoders)
            skipTrueHd()
            audioStep = 0
            languageChecked = false
            videoFailed = false
            warnedAudio = false
            warnedColours = false
        }
        val item = MediaItem.Builder()
            .setUri(url)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(osd.title).setSubtitle(osd.subtitle).build())
            .setSubtitleConfigurations(streamSubtitles(url))
            .build()
        if (exo is MpvPlayer) {
            exo.disc = discFile(url)
            exo.load(piecesOf(url).takeIf { it.size > 1 }?.let(DiscParts::joined) ?: url, pos.coerceAtLeast(0), item)
            exo.playWhenReady = true
            return
        }
        (exo as ExoPlayer).setMediaSource(
            joinedDisc(url, item) ?: DefaultMediaSourceFactory(if (discFile(url)) BluRay.Factory(dataSourceFor(url)) else dataSourceFor(url), extractors(url)).setLoadErrorHandlingPolicy(ConnectPolicy()).setSubtitleParserFactory(SafeSubtitleParserFactory()).createMediaSource(item),
            pos.coerceAtLeast(0),
        )
        val play = !stayPaused
        exo.prepare()
        exo.playWhenReady = play
    }

    /**
     * Subtitle files an add-on sent along with its link (Plexio passes Plex's external subtitles).
     * Only ones whose format can be told from the name or link are added.
     */
    private fun streamSubtitles(url: String): List<MediaItem.SubtitleConfiguration> {
        val src = PlaybackSession.sources.firstOrNull { it.directUrl == url }
            // A server's link can be to another of its addresses by the time it plays.
            ?: PlaybackSession.sources.firstOrNull { it.server != null && it.key == PlaybackSession.playingHash } ?: return emptyList()
        return src.subtitles.mapNotNull { st ->
            val hint = (st.label + " " + android.net.Uri.parse(st.url).path.orEmpty()).lowercase()
            val mime = when {
                "srt" in hint || "subrip" in hint -> MimeTypes.APPLICATION_SUBRIP
                "vtt" in hint -> MimeTypes.TEXT_VTT
                "ass" in hint.split(Regex("[^a-z]")) || "ssa" in hint -> MimeTypes.TEXT_SSA
                else -> return@mapNotNull null
            }
            val word = st.label.substringBefore('(').trim().substringBefore(' ')
            val lang = java.util.Locale.getAvailableLocales().firstOrNull { it.getDisplayLanguage(java.util.Locale.ENGLISH).equals(word, true) }?.language
                ?: word.takeIf { it.length in 2..3 }?.lowercase()
            MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(st.url))
                .setMimeType(mime).setLabel(st.label).setLanguage(lang).build()
        }.also { if (it.isNotEmpty()) AppLog.i("player", "${it.size} subtitle file(s) from ${if (src.server != null) "your server" else "the add-on"}") }
    }

    // ---------------------------------------------------------------- episodes

    private fun openEpisodes() {
        val d = session ?: return
        val seasons = d.seasons.map { it.number }.filter { it >= 1 }.sorted()
        osd.epSeasons = seasons
        loadSeason(season ?: seasons.firstOrNull() ?: 1, focusCurrent = true)
        osd.episodesOpen = true
    }

    private fun loadSeason(s: Int, focusCurrent: Boolean) {
        osd.epSeason = s
        osd.epList = emptyList()
        scope.launch {
            val list = PlaybackSession.episodes(graph, s)
            if (osd.epSeason != s) return@launch
            osd.epList = list
            osd.epIndex = if (focusCurrent) list.indexOfFirst { it.number == episode && it.season == season }.coerceAtLeast(0) else 0
        }
    }

    private fun changeSeason(d: Int) {
        val i = osd.epSeasons.indexOf(osd.epSeason)
        val target = osd.epSeasons.getOrNull(i + d) ?: return
        loadSeason(target, focusCurrent = target == season)
    }

    private fun episodesKey(code: Int): Boolean {
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> osd.epIndex = (osd.epIndex - 1).coerceAtLeast(0)
            KeyEvent.KEYCODE_DPAD_DOWN -> osd.epIndex = (osd.epIndex + 1).coerceAtMost((osd.epList.size - 1).coerceAtLeast(0))
            KeyEvent.KEYCODE_DPAD_LEFT -> changeSeason(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> changeSeason(1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                osd.epList.getOrNull(osd.epIndex)?.let { playEpisode(it) }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { osd.episodesOpen = false; showOsd(Zone.BUTTONS) }
            else -> return false
        }
        return true
    }

    /** Hands the episode back to the sources screen, which finds a source and starts it. */
    private fun playEpisode(ep: com.adamsbuilds.valflix.tmdb.Episode) {
        if (isFinishing) return
        if (ep.season == season && ep.number == episode) {
            osd.episodesOpen = false
            return
        }
        PlaybackSession.pending = ep
        saveProgress()
        finish()
    }

    /**
     * Clean, modern subtitles: white text with a soft shadow and no black box behind it, sized a
     * little larger and lifted off the bottom edge. Ignores the file's own colours/boxes so every
     * source looks the same (and the device's caption style doesn't add a background).
     */
    private fun styleSubtitles(view: PlayerView) {
        view.subtitleView?.apply {
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setStyle(
                androidx.media3.ui.CaptionStyleCompat(
                    android.graphics.Color.WHITE,
                    android.graphics.Color.TRANSPARENT,
                    android.graphics.Color.TRANSPARENT,
                    androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                    0xE6000000.toInt(),
                    android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL),
                )
            )
            setBottomPaddingFraction(0.09f)
        }
        applySubtitleSize()
    }

    /** Settings › Subtitle text size, in both players (straight away, also while a line is showing). */
    private fun applySubtitleSize() {
        val scale = SubtitleSize.of(graph.prefs.subtitleSize).scale
        view.subtitleView?.setFractionalTextSize(androidx.media3.ui.SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.08f * scale)
        (player as? MpvPlayer)?.setSubtitleScale(scale)
        showPictureSubs(changed = true)
    }

    /** The subtitles on screen now, as the file has them (normal player). */
    private var cues: List<androidx.media3.common.text.Cue> = emptyList()

    /** Picture subtitles at the chosen size ([changed]: it was just picked, so also when that's normal again). */
    private fun showPictureSubs(changed: Boolean = false) {
        if (cues.none { it.bitmap != null }) return
        val scale = SubtitleSize.of(graph.prefs.subtitleSize).scale
        if (scale == 1f && !changed) return
        val sv = view.subtitleView ?: return
        sv.setCues(PictureSubs.scaled(cues, scale, if (sv.height > 0) sv.width.toFloat() / sv.height else 16f / 9f))
    }

    /** Subtitles panel › Text size: each press is the next size, round to the smallest. */
    private fun nextSubtitleSize() {
        val size = SubtitleSize.of(graph.prefs.subtitleSize).next
        graph.prefs.subtitleSize = size.key
        AppLog.i("player", "subtitle size: ${size.label}")
        applySubtitleSize()
        loadTracks()
    }

    /** Touch controls or remote controls, after Settings › Visual Style (Auto decides from the device). */
    private fun isTouchDevice(): Boolean = when (graph.prefs.visualStyle) {
        "tv" -> false
        "touch" -> true
        else -> !com.adamsbuilds.valflix.ui.isTelevision(this) && packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    }

    /** True full screen: no status or navigation bar over the video (swipe from an edge to peek). */
    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun formatMs(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    /** Anime playing, with a dub or sub preference set ("" otherwise). */
    private val animePreference: String
        get() = if (session?.isAnime == true) graph.prefs.animeAudio else ""

    /** Audio languages to look for, most wanted first (empty = the file's default track). */
    private fun audioLanguages(): List<String> {
        val prefs = graph.prefs
        val mine = listOf(prefs.audioLanguage, prefs.audioLanguage2).filter { it.isNotBlank() }.distinct()
        return when (animePreference) {
            // Dub: your language (English if you haven't picked one).
            "dub" -> mine.ifEmpty { listOf("en") }
            // Sub: the original Japanese/Chinese/Korean track.
            "sub" -> listOfNotNull(session?.originalLanguage?.takeIf { it.isNotBlank() } ?: "ja")
            else -> mine
        }
    }

    /** The language full subtitles should be in when the audio isn't yours. */
    private fun foreignSubsLanguage(): String? {
        val prefs = graph.prefs
        prefs.foreignSubs.takeIf { it.isNotBlank() }?.let { return it }
        // Prefer sub on anime means subtitles, even without the foreign-audio setting.
        if (animePreference == "sub") return prefs.audioLanguage.ifBlank { "en" }
        return null
    }

    /** Default audio/subtitle choices from Settings › TV & Sound. */
    private fun applyLanguagePrefs(exo: Player) {
        val prefs = graph.prefs
        val b = exo.trackSelectionParameters.buildUpon()
        audioLanguages().takeIf { it.isNotEmpty() }?.let { b.setPreferredAudioLanguages(*it.toTypedArray()) }
        when (val sub = prefs.subtitleMode) {
            // No language and both flags ignored = nothing picked automatically; the subtitle button still works.
            "off" -> b.setPreferredTextLanguage(null)
                .setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED)
            "forced" -> b.setPreferredTextLanguage(null)
                .setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            else -> b.setPreferredTextLanguage(sub)
                .setIgnoredTextSelectionFlags(0)
                .setSelectUndeterminedTextLanguage(false)
        }
        exo.trackSelectionParameters = b.build()
    }

    /** Same language, whatever the spelling ("en", "eng", "en-US"). */
    private fun sameLanguage(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        fun norm(x: String) = runCatching { java.util.Locale.forLanguageTag(x.replace('_', '-')).isO3Language }.getOrNull()?.ifBlank { null }
            ?: x.lowercase().take(3)
        return norm(a) == norm(b)
    }

    private var languageChecked = false

    /** What a file's audio tracks are (logged once a play): codec, channels, language, and which one plays. */
    private var audioLogged: String? = null

    private fun logAudioTracks(tracks: Tracks) {
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (groups.isEmpty()) return
        val lines = groups.flatMapIndexed { gi, g ->
            (0 until g.length).map { i ->
                val f = g.getTrackFormat(i)
                val codec = when (f.sampleMimeType) {
                    androidx.media3.common.MimeTypes.AUDIO_E_AC3_JOC -> "DD+ Atmos (E-AC3 JOC)"
                    androidx.media3.common.MimeTypes.AUDIO_E_AC3 -> "DD+ (E-AC3)"
                    androidx.media3.common.MimeTypes.AUDIO_AC3 -> "Dolby Digital (AC3)"
                    androidx.media3.common.MimeTypes.AUDIO_AC4 -> "Dolby AC-4"
                    androidx.media3.common.MimeTypes.AUDIO_TRUEHD -> "TrueHD"
                    androidx.media3.common.MimeTypes.AUDIO_DTS, androidx.media3.common.MimeTypes.AUDIO_DTS_HD, androidx.media3.common.MimeTypes.AUDIO_DTS_EXPRESS -> "DTS (${f.sampleMimeType?.substringAfter('/')})"
                    androidx.media3.common.MimeTypes.AUDIO_AAC -> "AAC"
                    else -> f.sampleMimeType?.substringAfter('/') ?: "?"
                }
                val bits = listOfNotNull(
                    "#${gi + 1}",
                    f.language ?: "und",
                    f.label?.takeIf { it.isNotBlank() }?.let { "\"$it\"" },
                    codec,
                    if (f.channelCount > 0) "${f.channelCount}ch" else null,
                    if (f.bitrate > 0) "${f.bitrate / 1000}kbps" else null,
                    if ((f.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) "default" else null,
                    if (!g.isTrackSupported(i)) "can't play" else null,
                    if (g.isTrackSelected(i)) "<- playing" else null,
                )
                bits.joinToString(" ")
            }
        }
        val summary = lines.joinToString(" | ")
        if (summary == audioLogged) return
        audioLogged = summary
        AppLog.i("player", "audio tracks: $summary")
    }

    private fun audioEncodingName(enc: Int): String = when (enc) {
        C.ENCODING_AC3 -> "Dolby Digital"
        C.ENCODING_E_AC3 -> "DD+"
        C.ENCODING_E_AC3_JOC -> "DD+ Atmos"
        C.ENCODING_AC4 -> "AC-4"
        C.ENCODING_DOLBY_TRUEHD -> "TrueHD"
        C.ENCODING_DTS -> "DTS"
        C.ENCODING_DTS_HD -> "DTS-HD"
        else -> "encoding $enc"
    }

    /**
     * Once the file's tracks are known: full subtitles when the audio isn't your language (if that's
     * switched on), and a heads-up when you prefer dubs and this anime file has no dub.
     */
    private fun checkLanguages(exo: Player, tracks: Tracks) {
        if (languageChecked || trailer) return
        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audioGroups.isEmpty()) return
        languageChecked = true
        if (exo is ExoPlayer) {
            val sound = audioGroups.flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).language } }
            val yours = if (graph.prefs.audioLanguage.isBlank()) emptyList() else listOfNotNull(graph.prefs.audioLanguage, graph.prefs.audioLanguage2.ifBlank { null })
            val pass = PassOver
            if (pass.wrongLanguage(sound, yours, session?.originalLanguage) &&
                passOver(sound.filterNotNull().distinct().joinToString(","), "only has sound in ${sound.distinct().joinToString()}")) return
        }
        // A Blu-ray disc in the backup player: it chose its sound before the disc's languages were known.
        if (exo is MpvPlayer && discFile(playUrl)) {
            fun lang(g: Tracks.Group) = g.getTrackFormat(0).language
            val best = audioLanguages().firstNotNullOfOrNull { l -> audioGroups.firstOrNull { sameLanguage(lang(it), l) } }
            val on = audioGroups.firstOrNull { it.isSelected }
            if (best != null && on != null && !sameLanguage(lang(on), lang(best))) {
                AppLog.i("player", "audio: the disc's ${lang(best)} track instead of ${lang(on) ?: "und"}")
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(best.mediaTrackGroup, 0)).build()
            }
        }
        // The language switched to when the picked track was commentary (the switch lands after this runs).
        val switchedTo = preferFirstAudioTrack(exo, audioGroups)
        pickSubtitles(exo, tracks)
        autoFetchSubtitles(tracks)
        val prefs = graph.prefs
        val mine = prefs.audioLanguage.ifBlank { "en" }

        if (animePreference == "dub") {
            val wanted = audioLanguages()
            val hasDub = audioGroups.any { g -> (0 until g.length).any { i -> wanted.any { sameLanguage(g.getTrackFormat(i).language, it) } } }
            if (!hasDub) {
                val name = java.util.Locale.forLanguageTag(wanted.first()).getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { "English" }
                osd.notice = "No $name audio in this file"
                scope.launch {
                    kotlinx.coroutines.delay(12_000)
                    osd.notice = null
                }
            }
        } else {
            // Anything else: a file whose every audio track is labelled, and none in your language or the
            // title's own (a Russian dub of an American show, not a Korean drama in Korean), says so.
            val langs = audioGroups.flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).language } }
            val known = langs.isNotEmpty() && langs.all { !it.isNullOrBlank() && it != "und" && it != "mul" }
            val wanted = listOfNotNull(mine, prefs.audioLanguage2.ifBlank { null }, session?.originalLanguage?.ifBlank { null })
            // Audio language set to the file's default: no language wanted, so nothing to warn about.
            if (prefs.audioLanguage.isNotBlank() && known && langs.none { l -> wanted.any { sameLanguage(l, it) } }) {
                val name = java.util.Locale.forLanguageTag(mine).getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { "English" }
                AppLog.i("player", "no $name audio in this file (${langs.distinct().joinToString()}): offering another source")
                osd.notice = "No $name audio in this file"
                scope.launch {
                    kotlinx.coroutines.delay(12_000)
                    osd.notice = null
                }
            }
        }

        val subsLang = foreignSubsLanguage() ?: return
        val playing = switchedTo ?: audioGroups.firstOrNull { it.isSelected }?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).language } }
        // Unknown audio language: leave subtitles as they are.
        if (playing.isNullOrBlank() || playing == "und") return
        if (sameLanguage(playing, mine) || sameLanguage(playing, prefs.audioLanguage2)) return
        // The best full subtitle track in that language: not forced-only or commentary; plain before SDH.
        val full = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { g -> (0 until g.length).map { g to it } }
            .filter { (g, i) -> g.isTrackSupported(i) && sameLanguage(g.getTrackFormat(i).language, subsLang) && !trackKind(g, i).special }
        val (bestGroup, index) = full.firstOrNull { (g, i) -> !trackKind(g, i).sdh } ?: full.firstOrNull() ?: return
        val group = bestGroup.mediaTrackGroup
        AppLog.i("player", "audio is $playing: turning on $subsLang subtitles")
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(group, index))
            .build()
    }

    private fun trackKind(g: Tracks.Group, i: Int): TrackKind = g.getTrackFormat(i).let {
        TrackNames.describe(it.label, it.selectionFlags and C.SELECTION_FLAG_FORCED != 0, it.roleFlags)
    }

    /**
     * The file's flags alone don't say which subtitle track is which when a release only names them
     * ("Inglés Forzados", "Inglés Completos"). Forced only: the forced track in the audio's language
     * comes on. A subtitle language: its full track (not forced or commentary; plain before SDH).
     * When no name says so, a track with far fewer lines than another in its language counts as forced:
     * that takes a moment to find out, so this goes again once it's known ([counted]).
     */
    private fun pickSubtitles(exo: Player, tracks: Tracks, counted: Boolean = false) {
        val mode = graph.prefs.subtitleMode
        if (mode.isBlank() || mode == "off") return
        val text = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { g -> (0 until g.length).map { g to it } }
            .filter { (g, i) -> g.isTrackSupported(i) }
        if (text.isEmpty()) return
        val textOff = exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val selected = if (textOff) null else text.firstOrNull { (g, i) -> g.isTrackSelected(i) }
        val few = fewLines(tracks)
        val want = if (mode == "forced") {
            // Something's on already (full subtitles for foreign audio): it stays.
            if (counted && selected != null) return
            val audioLang = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                ?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).language } }
            if (audioLang.isNullOrBlank() || audioLang == "und") return
            val onLang = selected?.let { (g, i) -> g.getTrackFormat(i).language }
            val otherLanguage = !onLang.isNullOrBlank() && onLang != "und" && !sameLanguage(onLang, audioLang)
            if (selected != null && !otherLanguage && trackKind(selected.first, selected.second).let { it.forced && !it.commentary }) return
            text.firstOrNull { (g, i) ->
                val k = trackKind(g, i)
                k.forced && !k.commentary && sameLanguage(g.getTrackFormat(i).language, audioLang)
            } ?: text.firstOrNull { (g, i) ->
                g.getTrackFormat(i).let { it.id in few && sameLanguage(it.language, audioLang) } && !trackKind(g, i).let { it.commentary || it.description }
            } ?: run {
                // A track in another language that came on by itself (the file marks it as its default, or as forced):
                // not what Forced only is for. Full subtitles for foreign audio go on after this, when they're wanted.
                if (selected != null && otherLanguage && subsPickedFor != playUrl) {
                    AppLog.i("player", "subtitles: $onLang came on with $audioLang audio and only forced ones are wanted: turned off")
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                }
                if (text.count { (g, i) -> sameLanguage(g.getTrackFormat(i).language, audioLang) } > 1) countLines(wait = 1_500L)
                return
            }
        } else {
            val full = text.filter { (g, i) -> sameLanguage(g.getTrackFormat(i).language, mode) && !trackKind(g, i).special && g.getTrackFormat(i).id !in few }
            if (full.isEmpty()) return
            if (full.size > 1) countLines(wait = 1_500L)
            val best = full.firstOrNull { (g, i) -> !trackKind(g, i).sdh } ?: full.first()
            if (selected != null && sameLanguage(selected.first.getTrackFormat(selected.second).language, mode) &&
                !trackKind(selected.first, selected.second).special && selected.first.getTrackFormat(selected.second).id !in few && (trackKind(selected.first, selected.second).sdh == trackKind(best.first, best.second).sdh)
            ) return
            best
        }
        if (selected != null && selected.first === want.first && selected.second == want.second) return
        val f = want.first.getTrackFormat(want.second)
        AppLog.i("player", "subtitles: picking \"${f.label ?: f.language}\" (${if (mode == "forced") "forced" else "full $mode"}${if (counted) ", by its number of lines" else ""})")
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(want.first.mediaTrackGroup, want.second))
            .build()
    }

    /**
     * Among tracks in the language that was picked (your audio language settings decide that) with
     * the same number of channels, play the one the file marks as default, else the first in the
     * file, like Kodi, rather than the highest bitrate. Extra high-bitrate tracks some releases add
     * can be ones a soundbar can't decode, which plays as silence.
     */
    /** Returns the language of the track it switched to, when it switched to another language (else null). */
    private fun preferFirstAudioTrack(exo: Player, audioGroups: List<Tracks.Group>): String? {
        val playingGroup = audioGroups.firstOrNull { it.isSelected } ?: return null
        val pi = (0 until playingGroup.length).firstOrNull { playingGroup.isTrackSelected(it) } ?: return null
        val playing = playingGroup.getTrackFormat(pi)
        fun sameLang(a: String?, b: String?) =
            if (a.isNullOrBlank() || a == "und" || b.isNullOrBlank() || b == "und") (a.isNullOrBlank() || a == "und") && (b.isNullOrBlank() || b == "und")
            else sameLanguage(a, b)
        val all = audioGroups.flatMap { g -> (0 until g.length).map { g to it } }.filter { (g, i) -> g.isTrackSupported(i) }
        // Commentary or audio description picked for the main audio: the movie's own track in that language
        // instead. When there's none in that language (a Spanish film whose only English track is the director's
        // commentary), the main track in your second language, then the film's original language (TMDb's),
        // then the file's default main track, then its first.
        if (trackKind(playingGroup, pi).sideAudio) {
            val mains = all.filter { (g, i) -> !trackKind(g, i).sideAudio }
            fun isDefault(p: Pair<Tracks.Group, Int>) = (p.first.getTrackFormat(p.second).selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
            fun inLang(lang: String?): Pair<Tracks.Group, Int>? {
                if (lang.isNullOrBlank()) return null
                val m = mains.filter { (g, i) -> sameLang(g.getTrackFormat(i).language, lang) }
                return m.firstOrNull(::isDefault) ?: m.firstOrNull()
            }
            val prefs = graph.prefs
            val pick = inLang(playing.language) ?: inLang(prefs.audioLanguage2) ?: inLang(session?.originalLanguage)
                ?: mains.firstOrNull(::isDefault) ?: mains.firstOrNull() ?: return null
            val (g, i) = pick
            val lang = g.getTrackFormat(i).language ?: "und"
            AppLog.i("player", "audio: the picked track is commentary or audio description (\"${playing.label}\"): playing the main $lang track" +
                if (!sameLang(lang, playing.language)) " (no main ${playing.language ?: "und"} track)" else "")
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                .build()
            return lang.takeIf { !sameLang(it, playing.language) }
        }
        // TrueHD would be decoded here, which leaves its Atmos behind, and the file has the same sound as Dolby Digital+ Atmos, which can go out as it is.
        if (exo is ExoPlayer && playing.sampleMimeType == MimeTypes.AUDIO_TRUEHD && Listening.on != Listening.TV) {
            val pool = all.filter { (g, i) -> !trackKind(g, i).sideAudio }
            val pick = AudioDecoders.atmosInstead(playing, pool.map { (g, i) -> g.getTrackFormat(i) }, takesUntouched())?.let { pool[it] }
            if (pick != null) {
                AppLog.i("player", "audio: the file's Dolby Digital+ Atmos track, as TrueHD can't go out untouched here")
                switchedTo = pick.first.getTrackFormat(pick.second).sampleMimeType
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second)).build()
                return null
            }
        }
        // Settings › Listening on: another format of the same track suits what you're listening on better.
        if (Listening.on != Listening.AUTO && exo is ExoPlayer) {
            val pool = all.filter { (g, i) -> sameLang(g.getTrackFormat(i).language, playing.language) && !trackKind(g, i).sideAudio }
            val at = pool.indexOfFirst { (g, i) -> g === playingGroup && i == pi }
            // A Sound mode decodes everything here anyway: then what the equipment takes doesn't matter.
            val takes = takesUntouched()
            val pick = Listening.better(Listening.on, at, pool.map { (g, i) -> g.getTrackFormat(i) }, takes)?.let { pool[it] }
            if (pick != null) {
                AppLog.i("player", "audio: ${MediaInfo.audioCodec(pick.first.getTrackFormat(pick.second))} instead of ${MediaInfo.audioCodec(playing)} (listening on: ${Listening.on.label})")
                switchedTo = pick.first.getTrackFormat(pick.second).sampleMimeType
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second)).build()
            }
            if (pick != null || Listening.on == Listening.SURROUND) return null
        }
        val candidates = all.filter { (g, i) ->
            val f = g.getTrackFormat(i)
            f.channelCount == playing.channelCount && sameLang(f.language, playing.language) && !trackKind(g, i).sideAudio
        }
        if (candidates.size < 2) return null
        val (g, i) = candidates.firstOrNull { (g, i) -> (g.getTrackFormat(i).selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0 }
            ?: candidates.first()
        if (g === playingGroup && i == pi) return null
        val f = g.getTrackFormat(i)
        AppLog.i("player", "audio: picking the file's ${if ((f.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) "default" else "first"} ${f.language ?: "und"} ${f.channelCount}ch track over the ${playing.bitrate / 1000}kbps one")
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
            .build()
        return null
    }

    // ---------------------------------------------------------------- Info panel + stall log

    private var videoDecoderName: String? = null
    private var audioDecoderName: String? = null
    private var audioOut: String? = null
    private var bandwidthBps = 0L
    private var infoAt = 0L
    private var lastLoadErrorLog = 0L
    /** When playback started waiting for data (after it had been playing), and whether a skip caused it. */
    private var stallSince = 0L
    private var stallFromSkip = false
    /** Audio output set-ups for this source, and what happened to the audio lately (for the log). */
    private var audioInits = 0
    private var lastLoadAt = 0L
    /** When this source first started playing (audio set-ups before then are part of starting). */
    private var firstReadyAt = 0L
    private val audioEvents = ArrayDeque<Pair<Long, String>>()

    private fun noteAudioEvent(what: String) {
        val now = System.currentTimeMillis()
        synchronized(audioEvents) {
            audioEvents.addLast(now to what)
            while (audioEvents.size > 10) audioEvents.removeFirst()
        }
        val p = player
        AppLog.i("player", "audio: $what" + (p?.let { " at ${formatMs(it.currentPosition)}" } ?: ""))
    }

    /** HDMI/soundbar outputs coming and going: what usually makes the audio output start over. */
    private val audioDevices = object : android.media.AudioDeviceCallback() {
        private var started = false
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) {
            // The first call just lists what's already connected.
            if (!started) { started = true; return }
            outputChangedAt = System.currentTimeMillis()
            added.filter { it.isSink }.forEach { noteAudioEvent("output connected: ${deviceName(it)}") }
        }
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>) {
            outputChangedAt = System.currentTimeMillis()
            removed.filter { it.isSink }.forEach { noteAudioEvent("output disconnected: ${deviceName(it)}") }
        }
    }

    private fun deviceName(d: android.media.AudioDeviceInfo): String = when (d.type) {
        android.media.AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        android.media.AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI ARC"
        android.media.AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI eARC"
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
        android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
        else -> "type ${d.type}"
    } + (d.productName?.toString()?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")
    private var stallBufferedMs = 0L
    private var stallLogged = false
    private var wasReady = false

    private fun noteStall(state: Int) {
        val p = player ?: return
        val now = System.currentTimeMillis()
        when (state) {
            Player.STATE_BUFFERING -> if (wasReady && stallSince == 0L) {
                stallSince = now
                stallFromSkip = now - lastSeekAt < 1500
                stallLogged = false
                stallBufferedMs = p.totalBufferedDuration
            }
            Player.STATE_READY -> {
                // Every spinner during playback is logged, short ones too, with how much was buffered
                // when it started: plenty buffered means the internet wasn't what it waited on.
                if (stallSince > 0L && !stallFromSkip && now - stallSince >= 200) {
                    val ahead = stallBufferedMs / 1000.0
                    val cause = if (stallBufferedMs >= 2000) "data was there: a decoder or the audio output held it up" else "waiting on data"
                    AppLog.w("player", "spinner %.1f s at %s · %.1f s buffered ahead (%s)".format(java.util.Locale.US, (now - stallSince) / 1000.0, formatMs(p.currentPosition), ahead, cause))
                }
                stallSince = 0L
                if (!wasReady) firstReadyAt = now
                wasReady = true
            }
            else -> stallSince = 0L
        }
    }

    /** Dropped video frames on the source that's been playing, with the video's and the screen's rates. */
    private fun logFrames(why: String) {
        (player as? MpvPlayer)?.let { AppLog.i("player", it.summary()); return }
        runCatching {
            val exo = exoPlayer ?: return
            val c = exo.videoDecoderCounters ?: return
            c.ensureUpdated()
            val total = c.renderedOutputBufferCount + c.droppedBufferCount
            if (total <= 0) return
            val fps = (exo.videoFormat?.frameRate?.takeIf { it > 0 } ?: measuredFps.takeIf { it > 0 })?.let { "%.3f fps".format(java.util.Locale.US, it) } ?: "fps unknown"
            @Suppress("DEPRECATION")
            val hz = "%.2f Hz".format(java.util.Locale.US, windowManager.defaultDisplay.refreshRate)
            AppLog.i("player", "frames ($why): ${c.droppedBufferCount} dropped of $total, worst run ${c.maxConsecutiveDroppedBufferCount} · video $fps on a $hz screen")
        }
    }

    /** When the sound output last failed, until it's known whether earlier ones were in the way; 0: it hasn't. */
    private var sinkErrorAt = 0L
    private var releaseSaid = false

    /** For the log: why Android turned the sound output down (not enough memory for it, a format it won't open...). The player isn't told. */
    private fun androidsReason() {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            kotlinx.coroutines.delay(150)
            val lines = runCatching {
                val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "brief", "-t", "300", "--pid=${android.os.Process.myPid()}"))
                proc.inputStream.bufferedReader().useLines { seq ->
                    seq.filter { it.length > 2 && it[0] in "EW" && ("AudioTrack" in it || "AudioSystem" in it) && "ioConfigChanged" !in it }.toList()
                }
            }.getOrDefault(emptyList())
            lines.takeLast(4).distinct().forEach { AppLog.i("player", "sound, Android says: ${it.take(200)}") }
        }
    }

    /** After a sound output failed: the player tries it again once earlier ones are let go of, if it knows they are ([SoundReleases]). */
    private fun checkReleases(now: Long) {
        if (sinkErrorAt == 0L || now - sinkErrorAt < 500) return
        if ((SoundReleases.open() ?: 0) > 0) {
            if (!releaseSaid && now - sinkErrorAt > 3_000) { releaseSaid = true; AppLog.w("player", "sound: ${SoundReleases.words()} after 3 s") }
            return
        }
        sinkErrorAt = 0L
        releaseSaid = false
    }

    private val startWait = StartWait()
    /** For the log, when a copy doesn't start: pieces of the file read so far (finding the place to start takes several), and how much came in. */
    private var startReads = 0
    private var startBytes = 0L
    /** Bytes of video received, as they come. */
    private val cameIn = java.util.concurrent.atomic.AtomicLong()
    private val counting = object : androidx.media3.datasource.TransferListener {
        override fun onTransferInitializing(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
        override fun onTransferStart(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
        override fun onBytesTransferred(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean, bytesTransferred: Int) { cameIn.addAndGet(bytesTransferred.toLong()) }
        override fun onTransferEnd(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
    }
    /** Connections of its own for this copy, once it had to connect again; null: ValFlix's usual ones. */
    @Volatile private var ownLine: okhttp3.OkHttpClient? = null
    /** When the TV or receiver turned the sound down (TrueHD, say) before anything played; 0: it hasn't. */
    private var soundFailedAt = 0L

    /**
     * A copy that opened but never starts ([StartWait]): given up on like one that failed. Autoplay goes on to the
     * next; one you picked takes you back to what was playing, or to the list.
     */
    private fun neverStarted(p: Player, elapsed: Long): Boolean {
        if (trailer || wasReady || recovering || p !is ExoPlayer || castTarget != null || isFinishing) return false
        if (p.playbackState != Player.STATE_BUFFERING || !p.playWhenReady || p.playerError != null || away) return false
        // The sound couldn't be set up and the player is still waiting on it, without ever calling it an error:
        // the next way of playing the sound, as if it had.
        if (soundFailedAt > 0L && System.currentTimeMillis() - soundFailedAt >= SOUND_WAIT_MS) {
            soundFailedAt = 0L
            if (nextSound(p.audioFormat?.sampleMimeType ?: pickedAudio(p).orEmpty(), "never set up")) return true
        }
        // One you picked yourself is waited for; Autoplay has others to try.
        val preparing = easynewsFile(playUrl) != null && !(autoplay && playUrl == firstUrl)
        val s = startWait.over(elapsed, p.totalBufferedDuration, patient = preparing)
        if (s == null) {
            // Plenty is loaded and it still doesn't start: not the copy, but the sound or picture on this device. Set up again once.
            if (startWait.setUpAgain(p.totalBufferedDuration)) {
                val shown = p.videoDecoderCounters?.let { it.ensureUpdated(); "${it.queuedInputBufferCount} in, ${it.renderedOutputBufferCount} shown" } ?: "no decoder"
                AppLog.w("player", "${p.totalBufferedDuration / 1000} s loaded but it doesn't start (pictures: $shown · sound: ${if (audioInits > 0) "set up" else "not set up"}, ${SoundReleases.words()}): setting the player up again")
                p.stop()
                p.prepare()
                p.playWhenReady = true
                return true
            }
            if (!startWait.reconnect(cameIn.get())) return false
            AppLog.w("player", "nothing came in for ${StartWait.QUIET_MS / 1000} s (${cameIn.get() / 1024} KB so far, $startReads pieces read, on ${runCatching { java.net.URI(playUrl).host }.getOrNull()}): connecting again")
            if (preparing) Toast.makeText(this, "Easynews is getting this file ready. It can take up to a minute.", Toast.LENGTH_LONG).show()
            // Not on a connection that's kept open from before: that may be the one that went quiet.
            ownLine = Http.client.newBuilder().connectionPool(okhttp3.ConnectionPool()).build()
            p.stop()
            p.prepare()
            p.playWhenReady = true
            return true
        }
        startWait.reset()
        val why = "didn't start in $s s"
        AppLog.w("player", "this copy $why (${p.totalBufferedDuration / 1000} s loaded, length ${if (p.duration > 0) "known" else "not known yet"}, $startReads pieces read, ${startBytes / 1_048_576} MB, on ${runCatching { java.net.URI(playUrl).host }.getOrNull()})")
        if (revertSwitch(why) || copyDied(why)) return true
        p.stop()
        PlaybackEvents.lastFailedUrl = playUrl
        // Autoplay says nothing and tries the next one.
        if (!(autoplay && playUrl == firstUrl)) Toast.makeText(this, "This copy didn't start, so try another.", Toast.LENGTH_LONG).show()
        finish()
        return true
    }

    /** A wait that doesn't end gets logged while it's happening (it might never recover on its own). */
    private fun stillStalled(p: Player, now: Long) {
        if (stallSince == 0L || stallLogged || stallFromSkip || now - stallSince < 10_000 || !p.playWhenReady) return
        stallLogged = true
        AppLog.w("player", "still waiting for data after 10 s at ${formatMs(p.currentPosition)} (${p.totalBufferedDuration / 1000} s buffered, ${MediaInfo.kbps(bandwidthBps.toInt()) ?: "speed unknown"})")
    }

    private var lastSeekAt = 0L
    /** When the last skip was made, until its picture shows (0: none waiting). */
    private var skipShownAt = 0L

    /** The link or the source's name ends in an old format (AVI, WMV, MPG...). */
    private fun oldFileName(): Boolean =
        Codecs.isOldFile(playUrl) || Codecs.isOldFile(PlaybackSession.sources.firstOrNull { it.key == PlaybackSession.playingHash }?.name)

    /** Frames shown when last looked at, and since when that hasn't changed. */
    private var framesSeen = -1
    private var framesSince = 0L

    /**
     * Safety net for files the normal player reads badly: stuck for 6 seconds with plenty loaded, or the picture
     * frozen for 8 while the sound plays on. The backup player carries on from the same spot. Up to 1080p only, and
     * not HDR or Dolby Vision: the backup player isn't the one for those.
     */
    private fun stuckWithData(p: ExoPlayer, now: Long): Boolean {
        if (trailer || usedMpv || !p.playWhenReady || osd.casting != null) return false
        val v = p.videoFormat ?: return false
        if (v.height > 1088 || v.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || androidx.media3.common.ColorInfo.isTransferHdr(v.colorInfo)) return false
        if (stallSince > 0L && now - stallSince >= 6_000 && p.totalBufferedDuration >= 5_000) {
            return switchToMpv("stuck for ${(now - stallSince) / 1000} s with ${p.totalBufferedDuration / 1000} s loaded", announce = false)
        }
        val shown = p.videoDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount } ?: return false
        if (shown != framesSeen || !p.isPlaying || !hasWindowFocus()) { framesSeen = shown; framesSince = now; return false }
        if (shown > 0 && now - framesSince >= 8_000) {
            return switchToMpv("the picture froze for ${(now - framesSince) / 1000} s while the sound played", announce = false)
        }
        return false
    }

    private fun infoKey(code: Int): Boolean {
        val rows = osd.info.sumOf { it.rows.size + 1 }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> osd.infoRow = (osd.infoRow - 4).coerceAtLeast(0)
            KeyEvent.KEYCODE_DPAD_DOWN -> osd.infoRow = (osd.infoRow + 4).coerceAtMost((rows - 1).coerceAtLeast(0))
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> osd.infoOpen = false
            else -> return false
        }
        return true
    }

    /** Everything about what's playing, for video and audio heads. */
    private fun buildInfo(): List<InfoSection> {
        val p = player ?: return emptyList()
        val exo = exoPlayer
        fun selected(type: Int): androidx.media3.common.Format? = p.currentTracks.groups
            .firstOrNull { it.type == type && it.isSelected }
            ?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it) } }
        val v = exo?.videoFormat ?: selected(C.TRACK_TYPE_VIDEO)
        val a = exo?.audioFormat ?: selected(C.TRACK_TYPE_AUDIO)
        val t = selected(C.TRACK_TYPE_TEXT)
        val dur = p.duration.takeIf { it > 0 } ?: 0L
        val src = if (trailer) null else PlaybackSession.sources.firstOrNull { it.key == PlaybackSession.playingHash }
        val host = runCatching { android.net.Uri.parse(playUrl).host }.getOrNull()
        val out = mutableListOf<InfoSection>()

        val file = mutableListOf<Pair<String, String>>()
        if (trailer) file += "Source" to "YouTube trailer"
        src?.let { s ->
            file += "Release" to s.name
            if (s.sizeGb > 0) file += "Size" to "%.2f GB".format(java.util.Locale.US, s.sizeGb)
            if (s.packGb > 0) file += "Pack size" to "%.2f GB".format(java.util.Locale.US, s.packGb)
            if (s.quality.isNotBlank()) file += "Quality" to (listOf(s.quality) + s.tags).joinToString(" ")
            file += "Found by" to s.provider
            if (s.cachedOn.isNotEmpty()) file += "Through" to s.cachedOn.joinToString(" / ") { PlaybackSession.debridNames[it] ?: it.uppercase() }
        }
        (v ?: a)?.containerMimeType?.let { c ->
            file += "Container" to when (c) {
                MimeTypes.VIDEO_MATROSKA, MimeTypes.AUDIO_MATROSKA -> "Matroska (MKV)"
                MimeTypes.VIDEO_MP4, MimeTypes.AUDIO_MP4 -> "MP4"
                MimeTypes.VIDEO_WEBM, MimeTypes.AUDIO_WEBM -> "WebM"
                MimeTypes.VIDEO_MP2T -> "MPEG-TS"
                MimeTypes.APPLICATION_M3U8 -> "HLS"
                else -> c.substringAfter('/')
            }
        }
        host?.let { file += "Server" to it }
        if (dur > 0) file += "Length" to formatMs(dur)
        if (src != null && src.sizeGb > 0 && dur > 0) {
            MediaInfo.kbps((src.sizeGb * 1e9 * 8 / (dur / 1000.0)).toInt())?.let { file += "Overall bitrate" to it }
        }
        out += InfoSection("File", file)

        v?.let { f ->
            val vs = p.videoSize
            val w = if (vs.width > 0) vs.width else f.width
            val h = if (vs.height > 0) vs.height else f.height
            out += InfoSection("Video", listOfNotNull(
                "Codec" to MediaInfo.videoCodec(f),
                if (w > 0 && h > 0) "Resolution" to "$w × $h" + (if (f.pixelWidthHeightRatio > 0f && f.pixelWidthHeightRatio != 1f) " (pixel ratio %.2f)".format(java.util.Locale.US, f.pixelWidthHeightRatio) else "") else null,
                MediaInfo.fps(f.frameRate)?.let { "Frame rate" to it },
                "Dynamic range" to MediaInfo.dynamicRange(f) + (DolbyVision.converted?.let { " (from Dolby Vision $it)" } ?: ""),
                MediaInfo.colour(f)?.let { "Colour" to it },
                MediaInfo.bitDepth(f)?.let { "Bit depth" to "$it-bit" },
                MediaInfo.kbps(f.bitrate)?.let { "Bitrate" to it },
                MediaInfo.decoder(videoDecoderName)?.let { "Decoder" to it },
                exo?.videoDecoderCounters?.let { c -> "Dropped frames" to "${c.droppedBufferCount} of ${c.renderedOutputBufferCount + c.droppedBufferCount}" },
            ))
        }

        runCatching {
            val d = window.decorView.display
            val m = d?.mode
            @Suppress("DEPRECATION")
            val types: IntArray = d?.hdrCapabilities?.supportedHdrTypes ?: IntArray(0)
            val hdr = types.toList().mapNotNull {
                when (it) {
                    android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
                    android.view.Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
                    android.view.Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
                    4 -> "HDR10+"
                    else -> null
                }
            }.orEmpty()
            fun hz(r: Float) = "%.3f".format(java.util.Locale.US, r).trimEnd('0').trimEnd('.')
            // Built-in TVs draw their menus at 1080p and send video to the panel at its full
            // resolution: show the panel's (largest listed) mode as the output, the menus' below.
            val out4 = d?.supportedModes?.maxByOrNull { it.physicalWidth.toLong() * it.physicalHeight }
            val bigger = m != null && out4 != null && out4.physicalWidth.toLong() * out4.physicalHeight > m.physicalWidth.toLong() * m.physicalHeight
            out += InfoSection("Display", listOfNotNull(
                m?.let { "Output" to "${if (bigger) "${out4!!.physicalWidth} × ${out4.physicalHeight}" else "${it.physicalWidth} × ${it.physicalHeight}"} at ${hz(it.refreshRate)} Hz" },
                if (bigger) "Menus drawn at" to "${m!!.physicalWidth} × ${m.physicalHeight}" else null,
                "HDR it can show" to hdr.joinToString(", ").ifBlank { "none" },
                "Match frame rate" to if (graph.prefs.matchFrameRate) "On" else "Off",
            ))
        }

        a?.let { f ->
            out += InfoSection("Audio", listOfNotNull(
                "Codec" to MediaInfo.audioCodec(f),
                MediaInfo.channels(f.channelCount)?.let { "Channels" to it },
                f.sampleRate.takeIf { it > 0 }?.let { "Sample rate" to "$it Hz" },
                MediaInfo.kbps(f.bitrate)?.let { "Bitrate" to it },
                "Language" to (langName(f.language).ifBlank { f.language ?: "unknown" } + (f.label?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")),
                MediaInfo.decoder(audioDecoderName)?.let { "Decoder" to it },
                audioOut?.let { "Output" to it },
                "Sound" to if (player is MpvPlayer) SoundMode.ORIGINAL.label else (Sound.mode.label + if (Sound.changesSound) " (decoded in ValFlix)" else ""),
                AudioSync.offsetMs.takeIf { it != 0 }?.let { "Audio sync" to "$it ms" },
            ))
        }

        out += InfoSection("Subtitles", if (t == null) listOf("Showing" to "Off") else listOfNotNull(
            "Showing" to (langName(t.language).ifBlank { t.language ?: "unknown" } + (t.label?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")),
            "Format" to when (t.codecs ?: t.sampleMimeType) {
                MimeTypes.APPLICATION_SUBRIP -> "SRT"
                MimeTypes.TEXT_SSA -> "ASS / SSA"
                MimeTypes.APPLICATION_PGS -> "PGS (picture)"
                MimeTypes.APPLICATION_VOBSUB -> "VobSub (picture)"
                MimeTypes.TEXT_VTT -> "WebVTT"
                MimeTypes.APPLICATION_TTML -> "TTML"
                MimeTypes.APPLICATION_DVBSUBS -> "DVB (picture)"
                else -> (t.codecs ?: t.sampleMimeType)?.substringAfter('/') ?: "?"
            },
        ))

        out += InfoSection("Playback", listOfNotNull(
            "Player" to if (player is MpvPlayer) "Backup player (mpv)" else "Main player",
            "Picture" to (aspects.firstOrNull { it.first == aspect }?.second ?: "Fit"),
            "Position" to "${formatMs(p.currentPosition)} of ${formatMs(dur)}",
            "Buffered ahead" to "${p.totalBufferedDuration / 1000} s",
            MediaInfo.kbps(bandwidthBps.toInt().coerceAtLeast(0))?.let { "Download speed" to it },
            if (p.playbackParameters.speed != 1f) "Speed" to "${p.playbackParameters.speed}×" else null,
        ))
        (player as? MpvPlayer)?.stats()?.takeIf { it.isNotEmpty() }?.let { out += InfoSection("Backup player", it) }
        return out
    }

    // ---------------------------------------------------------------- subtitle search (OpenSubtitles)

    private var subResults: List<com.adamsbuilds.valflix.subs.SubResult> = emptyList()
    /** The link [subResults] were found for (another source means another search). */
    private var subResultsFor: String? = null
    private var subHash: Pair<String, String?>? = null
    private var subLoading = false
    /** The OpenSubtitles file showing now. */
    private var loadedSub: Long? = null
    /** A subtitle just added that should come on once the player lists it (its label). */
    private var pendingSubLabel: String? = null

    /** OpenSubtitles' codes for a setting's language (Portuguese and Chinese come in two kinds there). */
    private fun osLanguages(code: String): List<String> = when (val c = code.lowercase().substringBefore('-').substringBefore('_')) {
        "pt" -> listOf("pt-pt", "pt-br")
        "zh" -> listOf("zh-cn", "zh-tw")
        else -> listOf(c)
    }

    /** Languages to search, most wanted first: your subtitle language, foreign-audio subtitles, then audio languages. */
    private fun subLanguages(): List<String> {
        val p = graph.prefs
        return listOfNotNull(
            p.subtitleMode.takeIf { it != "off" && it != "forced" },
            p.foreignSubs, p.audioLanguage, p.audioLanguage2,
        ).filter { it.isNotBlank() }.flatMap { osLanguages(it) }.distinct().ifEmpty { listOf("en") }
    }

    /** OpenSubtitles' fingerprint of the file playing (worked out once per link). */
    private suspend fun fileHash(): String? {
        val url = playUrl
        subHash?.takeIf { it.first == url }?.let { return it.second }
        val host = runCatching { android.net.Uri.parse(url).host.orEmpty() }.getOrDefault("")
        val headers = if (host.endsWith("easynews.com") && graph.easynews.configured) mapOf("Authorization" to graph.easynews.authHeader()) else emptyMap()
        val h = com.adamsbuilds.valflix.subs.OpenSubtitles.hashOf(url, intent.getStringExtra("userAgent") ?: Http.USER_AGENT, headers)
        subHash = url to h
        return h
    }

    private suspend fun findSubtitles(languages: List<String>): List<com.adamsbuilds.valflix.subs.SubResult>? {
        val tv = type == MediaType.TV
        val release = PlaybackSession.sources.firstOrNull { it.key == PlaybackSession.playingHash }?.name
        val hash = fileHash()
        val fps = videoFps()
        val found = graph.subtitles.search(tmdbId, if (tv) season else null, if (tv) episode else null, languages, hash, release, fps)
        AppLog.i("subs", "OpenSubtitles: ${found?.size ?: "no answer"} for ${languages.joinToString(",")}" +
            (if (hash != null) " · file matched: ${found?.count { it.hashMatch } ?: 0}" else "") +
            (if (fps != null) " · video ${"%.3f".format(java.util.Locale.US, fps)} fps, ${found?.count { it.fpsMismatch(fps) } ?: 0} timed for another" else ""))
        return found
    }

    /** The playing video's frame rate, when the file says. */
    private fun videoFps(): Float? {
        val p = player ?: return null
        for (g in p.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO || !g.isSelected) continue
            for (i in 0 until g.length) if (g.isTrackSelected(i)) return g.getTrackFormat(i).frameRate.takeIf { it > 0f }
        }
        return null
    }

    private fun subOption(r: com.adamsbuilds.valflix.subs.SubResult, fps: Float?) = SourceOption(
        listOfNotNull(langName(r.language).ifBlank { r.language }, if (r.hashMatch) "Made for this file" else null).joinToString("  ·  "),
        listOfNotNull(
            r.release.ifBlank { null },
            if (r.fpsMismatch(fps)) "Timed for ${"%.3f".format(java.util.Locale.US, r.fps).trimEnd('0').trimEnd('.')} fps, may drift" else null,
            if (r.trusted) "Trusted" else null,
            if (r.forced) "Forced only" else null,
            if (r.hearingImpaired) "SDH" else null,
            if (r.aiTranslated || r.machineTranslated) "Machine translated" else null,
            "${r.downloads} downloads",
        ).joinToString("  ·  "),
        r.fileId == loadedSub,
    )

    private fun showSubResults() {
        val fps = videoFps()
        osd.subsList = subResults.take(80).map { subOption(it, fps) }
        osd.subsStatus = if (subResults.isEmpty()) "No subtitles found in your languages." else null
    }

    private fun openSubSearch() {
        osd.tracksOpen = false
        osd.subsOpen = true
        osd.subsBusy = -1
        osd.subsIndex = 0
        if (subResultsFor == playUrl && subResults.isNotEmpty()) {
            showSubResults()
            osd.subsIndex = subResults.indexOfFirst { it.fileId == loadedSub }.coerceAtLeast(0)
            return
        }
        osd.subsList = emptyList()
        osd.subsStatus = "Searching…"
        scope.launch {
            val found = findSubtitles(subLanguages())
            if (found == null) { osd.subsStatus = "Couldn't reach OpenSubtitles. Try again in a moment."; return@launch }
            subResults = found
            subResultsFor = playUrl
            showSubResults()
        }
    }

    private fun subsKey(code: Int): Boolean {
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> osd.subsIndex = (osd.subsIndex - 1).coerceAtLeast(0)
            KeyEvent.KEYCODE_DPAD_DOWN -> osd.subsIndex = (osd.subsIndex + 1).coerceAtMost((osd.subsList.size - 1).coerceAtLeast(0))
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> pickSubtitle(osd.subsIndex)
            // Back to Audio & Subtitles.
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { osd.subsOpen = false; osd.tracksOpen = true; loadTracks() }
            else -> return false
        }
        return true
    }

    private fun pickSubtitle(i: Int) {
        val r = subResults.getOrNull(i) ?: return
        if (subLoading) return
        if (r.fileId == loadedSub) { osd.subsOpen = false; showOsd(); return }
        subLoading = true
        osd.subsBusy = i
        scope.launch {
            val d = graph.subtitles.download(r, java.io.File(cacheDir, "subs"))
            subLoading = false
            osd.subsBusy = -1
            val file = d.file
            if (file == null) { osd.subsStatus = d.error ?: "Couldn't download the subtitles"; return@launch }
            addSubtitle(file, r)
            osd.subsOpen = false
            showOsd()
            Toast.makeText(this@PlayerActivity, "Subtitles on${d.remaining?.let { " · $it downloads left today" } ?: ""}", Toast.LENGTH_SHORT).show()
        }
    }

    /** Puts a downloaded subtitle file into the player and turns it on, carrying on from the same spot. */
    private fun addSubtitle(file: java.io.File, r: com.adamsbuilds.valflix.subs.SubResult) {
        val label = "OpenSubtitles · ${r.release.take(60).ifBlank { r.language }}"
        loadedSub = r.fileId
        (player as? MpvPlayer)?.let { it.addSubtitle(file.absolutePath, label, r.language); return }
        val exo = exoPlayer ?: return
        if (piecesOf(playUrl).size > 1) {
            loadedSub = null
            Toast.makeText(this, "Downloaded subtitles can't be added to this disc: its movie is in several files.", Toast.LENGTH_LONG).show()
            return
        }
        val item = exo.currentMediaItem ?: return
        val config = MediaItem.SubtitleConfiguration.Builder(android.net.Uri.fromFile(file))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage(r.language)
            .setLabel(label)
            .setId("os-${r.fileId}")
            .build()
        val configs = item.localConfiguration?.subtitleConfigurations.orEmpty().filter { it.id != config.id } + config
        pendingSubLabel = label
        val pos = exo.currentPosition
        val play = exo.playWhenReady
        lastSeekAt = System.currentTimeMillis()
        AppLog.i("subs", "loading ${r.language} subtitles at ${formatMs(pos)}")
        // The file's own link as before, plus the downloaded file on this device.
        val link: androidx.media3.datasource.DataSource.Factory = if (discFile(playUrl)) BluRay.Factory(dataSourceFor(playUrl)) else dataSourceFor(playUrl)
        val factory = DefaultMediaSourceFactory(androidx.media3.datasource.DefaultDataSource.Factory(this, link), extractors(playUrl)).setLoadErrorHandlingPolicy(ConnectPolicy())
            .setSubtitleParserFactory(SafeSubtitleParserFactory())
        exo.setMediaSource(factory.createMediaSource(item.buildUpon().setSubtitleConfigurations(configs).build()), pos)
        exo.prepare()
        exo.playWhenReady = play
    }

    /** Turns on a subtitle file just added, once the player lists it. */
    private fun selectAddedSubtitle(tracks: Tracks) {
        val label = pendingSubLabel ?: return
        val p = player ?: return
        for (g in tracks.groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until g.length) {
                if (g.getTrackFormat(i).label != label) continue
                pendingSubLabel = null
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                    .build()
                return
            }
        }
    }

    /**
     * Settings › Auto-fetch subtitles: when you'd have subtitles on (a subtitle language, or the
     * foreign-audio ones) and the file has none in that language, the best OpenSubtitles match
     * comes on by itself.
     */
    private fun autoFetchSubtitles(tracks: Tracks) {
        val prefs = graph.prefs
        if (!prefs.subsAuto || trailer || tmdbId <= 0) return
        val mode = prefs.subtitleMode
        val audio = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            ?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).language } }
        val mine = prefs.audioLanguage.ifBlank { "en" }
        val wanted = when {
            mode.isNotBlank() && mode != "off" && mode != "forced" -> mode
            !audio.isNullOrBlank() && audio != "und" && !sameLanguage(audio, mine) && !sameLanguage(audio, prefs.audioLanguage2) -> foreignSubsLanguage()
            else -> null
        } ?: return
        val has = tracks.groups.any { g ->
            g.type == C.TRACK_TYPE_TEXT && (0 until g.length).any { i ->
                val f = g.getTrackFormat(i)
                sameLanguage(f.language, wanted) && !trackKind(g, i).special
            }
        }
        if (has) return
        AppLog.i("subs", "no $wanted subtitles in the file: fetching from OpenSubtitles")
        scope.launch {
            val found = findSubtitles(osLanguages(wanted)) ?: return@launch
            val best = found.firstOrNull { !it.forced } ?: return@launch
            if (subResultsFor != playUrl) { subResults = found; subResultsFor = playUrl }
            val d = graph.subtitles.download(best, java.io.File(cacheDir, "subs"))
            val file = d.file ?: run { d.error?.let { AppLog.w("subs", "auto-fetch: $it") }; return@launch }
            addSubtitle(file, best)
        }
    }

    /** Back to the sources (the next one plays by itself when autoplay picked this one). */
    private fun tryAnotherSource() {
        osd.notice = null
        PlaybackEvents.lastFailedUrl = playUrl
        PlaybackEvents.lastStartedUrl = null
        finish()
    }

    /** Where the credits start: from the segment databases when they make sense, else the last 40 seconds. */
    private fun creditsAt(dur: Long): Long =
        segments.creditsStart?.takeIf { it >= dur / 2 && it < dur } ?: (dur - 40_000)

    /**
     * Reached the credits (or 90%) of a proper-length video: it counts as watched everywhere, in
     * ValFlix's own progress, Trakt/Simkl and the TV's Watch Next row.
     */
    private fun isFinished(pos: Long, dur: Long): Boolean =
        dur > 5 * 60_000 && (pos >= creditsAt(dur) || pos >= dur * 0.9)

    /** Not behind the spot there was, until this has played a while ([ResumeSpot.keep]). Casting's clock isn't this one. */
    private fun kept(pos: Long, dur: Long): Long =
        if (castTarget != null) pos else ResumeSpot.keep(pos, dur, if (knownMs > 0) knownMs else (dur * knownPct / 100f).toLong(), playedMs)

    private fun saveProgress() {
        if (trailer || superseded) return
        val (at, dur) = spot() ?: return
        val pos = kept(at, dur)
        PlaybackSession.spot = ResumeSpot(progressKey, if (isFinished(pos, dur)) dur else pos, dur, System.currentTimeMillis())
        // An unmatched cloud file keeps its own resume point, apart from your titles' progress.
        if (tmdbId < 0) { graph.prefs.set("cloudpos.$tmdbId", if (isFinished(pos, dur)) "" else "$pos|$dur"); return }
        // Finished: saved as the end, so Next Episode moves on to the next one.
        graph.prefs.saveProgress(progressKey, if (isFinished(pos, dur)) dur else pos, dur, meta)
    }

    /**
     * Where playback is and how long the file is. While the file is loaded that's the player's own
     * point; while a link is still starting or has failed, the last point known before that.
     */
    private fun spot(): Pair<Long, Long>? {
        // Casting: where the TV has got to.
        if (castTarget != null && castSeenPlaying && osd.castDur > 0) return osd.castPos to osd.castDur
        val p = player ?: return null
        if (p.duration > 0 && wasReady) return p.currentPosition to p.duration
        return if (lastDur > 0) lastPos to lastDur else null
    }

    /** What Now Playing was last told: playing, paused, or nothing yet (null). */
    private var liveSent: Boolean? = null
    private var liveJob: kotlinx.coroutines.Job? = null

    /**
     * Tells the services that follow along live (WeTrakr's Now Playing) that playback started, paused,
     * resumed or jumped. Waits 2.5 s for things to settle (a quick pause and play, a run of jumps) and
     * sends only a change, or the new spot after a jump ([force]).
     */
    private fun liveUpdate(force: Boolean = false) {
        if (trailer || tmdbId < 0 || superseded || reported || castTarget != null) return
        liveJob?.cancel()
        liveJob = scope.launch {
            delay(2_500)
            if (reported || superseded) return@launch
            val p = player ?: return@launch
            val playing = p.playWhenReady
            if (!force && liveSent == playing) return@launch
            if (liveSent == null && !playing) return@launch
            val (pos, dur) = spot() ?: return@launch
            if (dur <= 0) return@launch
            liveSent = playing
            val event = WatchEvent(type, tmdbId, season, episode, pos * 100.0 / dur, pos, dur)
            val providers = graph.providers
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { runCatching { providers.playing(event, playing) } }
        }
    }

    private fun reportWatch() {
        // Unmatched cloud files (negative ids) aren't a title any service knows.
        if (reported || trailer || tmdbId < 0 || superseded) return
        val (at, dur) = spot() ?: return
        val pos = kept(at, dur)
        reported = true
        // Said already (when the copy stopped), and nothing's played since.
        if (pos == reportedPos && liveSent == null) return
        reportedPos = pos
        liveJob?.cancel()
        // Stopped at the credits: sent as fully watched, so the watch provider marks it watched too.
        val pct = if (isFinished(pos, dur)) 100.0 else pos * 100.0 / dur
        val event = WatchEvent(type, tmdbId, season, episode, pct, if (pct >= 100.0) dur else pos, dur)
        WatchReport.send(graph, event)
    }

    private fun isOk(code: Int) = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER

    private val handledKeys = setOf(
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BACK,
        KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD, KeyEvent.KEYCODE_MENU,
    )

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code !in handledKeys) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) { onUserInteraction(); onKey(code, event.repeatCount) }
        return true
    }

    private fun onKey(code: Int, repeat: Int) {
        // Loading page: Back cancels, OK stops Autoplay and shows the source list.
        if (osd.loading != null) {
            val back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
            val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (repeat == 0 && back) closeByBack() else if (repeat == 0 && ok) chooseSourceWhileLoading()
            return
        }
        val p = player ?: return
        // Casting (phones): Back leaves the player (the TV carries on), or closes the device list.
        if (osd.casting != null || osd.castOpen) {
            val back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
            if (back && repeat == 0) { if (osd.casting != null) closeByBack() else closeCastList() }
            return
        }
        // "Are you still watching?": Left/Right pick, OK chooses, Back leaves.
        if (osd.stillWatching != null) {
            val back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
            when {
                repeat > 0 -> {}
                code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_UP -> osd.stillFocus = 0
                code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_DPAD_DOWN -> osd.stillFocus = 1
                isOk(code) -> stillChoice(osd.stillFocus)
                code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_MEDIA_PLAY -> stillChoice(0)
                back -> stillChoice(1)
            }
            return
        }
        if (osd.infoOpen) { infoKey(code); return }
        if (osd.subsOpen) { subsKey(code); return }
        if (osd.tracksOpen) { tracksKey(code); return }
        if (osd.sourcesOpen) { sourcesKey(code); return }
        if (osd.episodesOpen) { episodesKey(code); return }

        // Media keys work the same everywhere.
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> { press(OsdButton.PLAY); showOsd(); return }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (stoppedHere) openSources() else p.play(); return }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { p.pause(); showOsd(); return }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> { showOsd(Zone.SEEK); scrub(1, repeat); return }
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> { showOsd(Zone.SEEK); scrub(-1, repeat); return }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { if (session != null) PlaybackSession.next?.let { playEpisode(it) }; return }
            KeyEvent.KEYCODE_MENU -> { if (repeat == 0) press(OsdButton.AUDIO); return }
            KeyEvent.KEYCODE_INFO -> { if (repeat == 0) { if (osd.infoOpen) osd.infoOpen = false else press(OsdButton.INFO) }; return }
        }

        val back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
        if (back && repeat > 0) return

        // Next episode card (controls hidden): Left/Right pick, OK chooses, Back = keep watching.
        if (osd.nextCard != null && !osd.visible) {
            when {
                code == KeyEvent.KEYCODE_DPAD_LEFT -> osd.nextFocus = 0
                code == KeyEvent.KEYCODE_DPAD_RIGHT -> osd.nextFocus = 1
                isOk(code) -> if (repeat == 0) actions.nextChoice(osd.nextFocus)
                back -> dismissNext()
                else -> { dismissNext(); showOsd() }
            }
            return
        }

        // "No English audio" heads-up (controls hidden): OK tries another source, Back just hides it.
        if (osd.notice != null && !osd.visible && (isOk(code) || back)) {
            if (repeat == 0) { if (isOk(code)) tryAnotherSource() else osd.notice = null }
            return
        }

        if (!osd.visible) {
            when {
                back -> closeByBack()
                // OK just brings the controls up (seek bar focused); a second OK there pauses.
                isOk(code) -> if (repeat == 0) {
                    if (osd.skipLabel != null) skipSegment() else showOsd(Zone.SEEK)
                }
                code == KeyEvent.KEYCODE_DPAD_LEFT -> { showOsd(Zone.SEEK); scrub(-1, repeat) }
                code == KeyEvent.KEYCODE_DPAD_RIGHT -> { showOsd(Zone.SEEK); scrub(1, repeat) }
                code == KeyEvent.KEYCODE_DPAD_UP -> showOsd(if (osd.skipLabel != null) Zone.SKIP else Zone.SEEK)
                code == KeyEvent.KEYCODE_DPAD_DOWN -> showOsd(Zone.BUTTONS)
            }
            return
        }

        hideAt = System.currentTimeMillis() + 5_000
        if (back) {
            if (osd.scrubTo != null) { handler.removeCallbacks(commitScrub); osd.scrubTo = null } else hideOsd()
            return
        }
        when (osd.zone) {
            Zone.SKIP -> when {
                isOk(code) -> if (repeat == 0) skipSegment()
                code == KeyEvent.KEYCODE_DPAD_DOWN -> osd.zone = Zone.SEEK
            }
            Zone.SEEK -> when {
                code == KeyEvent.KEYCODE_DPAD_LEFT -> scrub(-1, repeat)
                code == KeyEvent.KEYCODE_DPAD_RIGHT -> scrub(1, repeat)
                code == KeyEvent.KEYCODE_DPAD_DOWN -> { applyScrub(); osd.zone = Zone.BUTTONS }
                code == KeyEvent.KEYCODE_DPAD_UP -> if (osd.skipLabel != null) osd.zone = Zone.SKIP
                isOk(code) -> if (repeat == 0) { if (osd.scrubTo != null) applyScrub() else press(OsdButton.PLAY) }
            }
            Zone.BUTTONS -> when {
                code == KeyEvent.KEYCODE_DPAD_LEFT -> osd.button = (osd.button - 1).coerceAtLeast(0)
                code == KeyEvent.KEYCODE_DPAD_RIGHT -> osd.button = (osd.button + 1).coerceAtMost(osd.buttons.size - 1)
                code == KeyEvent.KEYCODE_DPAD_UP -> osd.zone = Zone.SEEK
                isOk(code) -> if (repeat == 0) osd.buttons.getOrNull(osd.button)?.let { press(it) }
            }
        }
    }

    /** Closing, and only waiting for the sound to be let go of. */
    private var leaving = false
    /** The sound goes out untouched and the TV is on the film's rate: as this screen goes, the TV changes back with the sound still open. */
    private fun soundAndRate() = !trailer && castTarget == null && untouchedNow() && window.attributes.preferredDisplayModeId != 0

    /**
     * Dolby or DTS going out untouched is closed before this screen goes, as going takes the TV back to its usual rate:
     * with the output still open then, a SHIELD's sound system hung for 12 seconds, and ValFlix with it.
     */
    override fun finish() {
        if (leaving) return
        val exo = exoPlayer
        if (exo == null || isFinishing || !soundAndRate()) { super.finish(); return }
        leaving = true
        saveProgress()
        logFrames("end of playback")
        val from = System.currentTimeMillis()
        exo.stop()
        fun look() {
            val waited = System.currentTimeMillis() - from
            // (It's let go of a moment after the player stops. Never long: it closes either way.)
            if (waited < 120 || waited < 900 && (SoundReleases.open() ?: 0) > 0) { handler.postDelayed({ look() }, 30); return }
            AppLog.i("player", "sound: closed before the TV goes back to its usual rate ($waited ms)")
            super.finish()
        }
        look()
    }

    override fun onPause() {
        super.onPause()
        saveProgress()
        player?.pause()
    }

    override fun onResume() {
        super.onResume()
        // Back from the lock screen while casting: where has the TV got to?
        if (castTarget != null) scope.launch { pollCast() }
    }

    override fun onStop() {
        super.onStop()
        if (isFinishing) { reportWatch(); return }
        // Casting carries on without the player.
        if (player == null || castTarget != null) return
        away = true
        // Paused by now: told right away, as the ticking stops here.
        checkedInAt = 0L
        player?.let { checkIn(it, System.currentTimeMillis()) }
        handler.removeCallbacks(saver)
        handler.removeCallbacks(ticker)
        // (See [finish]: the TV changes its rate now, so the sound can't stay open for the minute.)
        if (soundAndRate()) park("the TV goes back to its usual rate") else handler.postDelayed(letGo, 60_000)
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(letGo)
        if (!away) return
        away = false
        val p = player ?: return
        lastTick = 0L
        handler.removeCallbacks(saver); handler.postDelayed(saver, 10_000)
        handler.removeCallbacks(ticker); handler.post(ticker)
        if (parked) {
            parked = false
            stayPaused = true
            AppLog.i("player", "back: loading the video again at ${formatMs(lastPos)}, paused")
            p.prepare()
        } else AppLog.i("player", "back: the video is still loaded, paused at ${formatMs(p.currentPosition)}")
        // Paused, so the controls stay up.
        if (osd.loading == null && osd.nextCard == null && osd.stillWatching == null) showOsd()
    }

    override fun onDestroy() {
        runCatching { Chromecast.stopDiscovery(this) }
        handler.removeCallbacks(saver)
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(commitScrub)
        scope.cancel()
        saveProgress()
        reportWatch()
        checkOut()
        if (!trailer) runCatching {
            // TV home screen row: what's in progress, and the next episode after one was finished.
            val p = player
            if (p != null && session != null && type == MediaType.TV && p.duration > 0 &&
                (isFinished(p.currentPosition, p.duration) || p.currentPosition >= p.duration * 0.9)) {
                PlaybackSession.next?.let { n -> com.adamsbuilds.valflix.tv.WatchNext.setNextUp(graph.prefs, tmdbId, n.season, n.number, n.name, n.stillPath, meta) }
            }
            com.adamsbuilds.valflix.tv.WatchNext.sync(this, graph.prefs)
        }
        if (!leaving) logFrames(if (superseded) "closed, replaced by a newer player" else "end of playback")
        if (current?.get() === this) current = null
        runCatching { (getSystemService(AUDIO_SERVICE) as android.media.AudioManager).unregisterAudioDeviceCallback(audioDevices) }
        // A player that's slow to close has gone on to crash the app: what the system said is kept while it's there.
        val closing = android.os.SystemClock.elapsedRealtime()
        player?.release()
        player = null
        val took = android.os.SystemClock.elapsedRealtime() - closing
        if (took >= 300) {
            AppLog.w("player", "closing the player took $took ms (picture: ${videoDecoderName ?: "?"}, sound: ${audioDecoderName ?: "untouched"})")
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { AppLog.saveSystemLog() }
        }
        super.onDestroy()
        // Offcloud items added only to make this link are removed now that playback is over
        // (including the old source's, if a switch was still starting).
        switchBack?.let { com.adamsbuilds.valflix.debrid.PlaybackCleanup.restore(it.cleanup) }
        switchBack = null
        if (!trailer) com.adamsbuilds.valflix.debrid.PlaybackCleanup.runAll()
    }
}
