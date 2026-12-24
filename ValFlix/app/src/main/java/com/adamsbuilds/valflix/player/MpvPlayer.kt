package com.adamsbuilds.valflix.player

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import com.adamsbuilds.valflix.core.AppLog
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.jdtech.mpv.MPVLib

/**
 * ValFlix's backup player: mpv (with its own FFmpeg), for video the TV's decoders can't play
 * (10-bit H.264 anime, VC-1, ...) and for old formats (Xvid/DivX, AVI, WMV, MPG). It decodes in software where it has to. It's wrapped as a Media3
 * [Player], so the player screen, controls, tracks panel, resume points and scrobbling work the same
 * as with the normal player. mpv draws its own subtitles (styled anime subtitles included).
 *
 * The mpv and FFmpeg bundled with ValFlix are built without their GPL parts (LGPL), by the
 * valflix-mpv workflow.
 *
 * Every call into mpv runs on one background thread ([bg]): mpv can hold a call while it's busy
 * opening a link, and on the main thread that would freeze the app. Its events come back to the
 * main thread, where the player's state lives.
 */
@UnstableApi
class MpvPlayer(context: Context, private val userAgent: String, private val headers: Map<String, String>) :
    SimpleBasePlayer(Looper.getMainLooper()) {

    companion object {
        /** True when the backup player is in this build, its libraries load here, and Android is 8.0+. */
        val available: Boolean by lazy {
            Build.VERSION.SDK_INT >= 26 &&
                runCatching { Class.forName("dev.jdtech.mpv.MPVLib"); true }.getOrDefault(false)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val mpv: MPVLib = MPVLib.create(context) ?: throw IllegalStateException("mpv didn't start")
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "mpv-calls") }
    private val appContext = context.applicationContext

    /** Runs [block] on the mpv thread, in order. */
    private fun bg(block: () -> Unit) {
        if (released) return
        runCatching { worker.execute { if (!destroyed) runCatching(block).onFailure { AppLog.w("mpv", "call failed: ${it.message}") } } }
    }
    @Volatile private var destroyed = false
    private var pausedForCache = false
    private var seeking = false

    private var mediaItem: MediaItem = MediaItem.EMPTY
    private var url: String? = null
    private var playWhenReady = true
    private var state = Player.STATE_IDLE
    private var error: PlaybackException? = null
    private var durationMs = C.TIME_UNSET
    private var lastPosMs = 0L
    private var cacheSecs = 0.0
    private var buffering = false
    private var loaded = false
    private var eof = false
    private var videoSize = VideoSize.UNKNOWN
    private var tracks = Tracks.EMPTY
    private var params = TrackSelectionParameters.DEFAULT
    private var speed = 1f
    private var surface: Surface? = null
    private var surfaceView: SurfaceView? = null
    private var released = false
    /** Tells the player view a picture is showing, once per file (it keeps a black cover until then). */
    private var firstFrame = false
    private var newFrame = false

    init { bg { setUp() } }

    private fun setUp() {
        fun opt(name: String, value: String) = mpv.setOptionString(name, value)
        opt("config", "no")
        opt("load-scripts", "no")
        opt("ytdl", "no")
        opt("input-default-bindings", "no")
        opt("idle", "yes")
        opt("osd-level", "0")
        // Lighter scaling, so weak TV chips keep up while decoding in software.
        opt("profile", "fast")
        opt("vo", "gpu")
        opt("gpu-context", "android")
        opt("opengl-es", "yes")
        // The TV's decoders where they can (handed to the GPU directly, or copied back), software
        // where they can't.
        opt("hwdec", "mediacodec,mediacodec-copy")
        // MPEG-4 (Xvid/DivX, mostly old AVIs) and MPEG-2 (DVDs) are left to software: the TV's decoder showed one
        // picture of an Xvid and froze while the sound played on (NVIDIA Shield), and these are light to decode.
        opt("hwdec-codecs", "h264,hevc,vp8,vp9,av1")
        opt("ao", "audiotrack,opensles")
        opt("audio-channels", "auto-safe")
        opt("cache", "yes")
        opt("demuxer-max-bytes", "128MiB")
        opt("demuxer-max-back-bytes", "32MiB")
        opt("user-agent", userAgent)
        if (headers.isNotEmpty()) opt("http-header-fields", headers.entries.joinToString(",") { "${it.key}: ${it.value}" })
        opt("network-timeout", "30")
        // https: check certificates against the ones Android trusts.
        val ca = caBundle()
        if (ca != null) { opt("tls-ca-file", ca); opt("tls-verify", "yes") } else opt("tls-verify", "no")
        opt("sub-auto", "no")
        opt("subs-with-matching-audio", "no")
        mpv.requestLogMessages("info")
        mpv.init()
        applySound()
        mpv.addLogObserver(object : MPVLib.LogObserver {
            override fun logMessage(prefix: String, level: Int, text: String) {
                // Errors, plus which decoder it picked (hardware or software).
                if (level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR ||
                    (prefix == "vd" && (text.contains("hardware decoding", true) || text.startsWith("Using software")))
                ) AppLog.w("mpv", "$prefix: ${text.trim()}")
            }
        })
        mpv.addObserver(object : MPVLib.EventObserver {
            override fun event(eventId: Int) = main.post { onEvent(eventId) }.let { }
            override fun eventEndFile(reason: Int, error: Int) = main.post { onEndFile(reason, error) }.let { }
            override fun eventProperty(property: String, value: Double) = main.post { onDouble(property, value) }.let { }
            override fun eventProperty(property: String, value: Long) = main.post { onDouble(property, value.toDouble()) }.let { }
            override fun eventProperty(property: String, value: Boolean) = main.post { onFlag(property, value) }.let { }
            override fun eventProperty(property: String, value: String) = main.post { onString(property) }.let { }
        })
        mpv.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("demuxer-cache-time", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("seeking", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("width", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("height", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("track-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("aid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
        mpv.observeProperty("sid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
    }

    /**
     * Android's trusted certificates as one PEM file for mpv's https (it has no list of its own).
     * Remade weekly, so updated or user-added certificates come in.
     */
    private fun caBundle(): String? = runCatching {
        val f = java.io.File(appContext.cacheDir, "mpv-ca.pem")
        if (!f.exists() || f.length() < 1000 || System.currentTimeMillis() - f.lastModified() > 7 * 86_400_000L) {
            val ks = java.security.KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            val pem = StringBuilder()
            for (alias in ks.aliases()) {
                val c = ks.getCertificate(alias) as? java.security.cert.X509Certificate ?: continue
                pem.append("-----BEGIN CERTIFICATE-----\n")
                    .append(android.util.Base64.encodeToString(c.encoded, android.util.Base64.DEFAULT))
                    .append("-----END CERTIFICATE-----\n")
            }
            if (pem.isEmpty()) return@runCatching null
            f.writeText(pem.toString())
        }
        f.absolutePath
    }.onFailure { AppLog.w("mpv", "no certificate list: ${it.message}") }.getOrNull()

    /** Plays [link] from [startMs] (title/metadata from [item]). */
    fun load(link: String, startMs: Long, item: MediaItem = mediaItem) {
        mediaItem = item
        url = link
        firstFrame = false
        error = null
        eof = false
        loaded = false
        state = Player.STATE_BUFFERING
        applyLanguages()
        syncAudio()
        val start = if (startMs > 0) "%.3f".format(java.util.Locale.US, startMs / 1000.0) else "none"
        val pause = !playWhenReady
        bg {
            mpv.setPropertyString("start", start)
            mpv.setPropertyBoolean("pause", pause)
            mpv.command(arrayOf("loadfile", link, "replace"))
        }
        lastPosMs = startMs
        invalidateState()
    }

    /** Settings › audio sync (positive = sound later), as with the normal player. */
    fun syncAudio() {
        val delay = AudioSync.offsetMs / 1000.0
        bg { mpv.setPropertyDouble("audio-delay", delay) }
    }

    /**
     * Player › Sound for mpv: Dialogue boost and Night mode fold surround down to stereo with the
     * centre raised, then even out the loudness (mpv's own filters); Original clears them.
     */
    fun applySound() {
        val mode = Sound.mode
        bg {
            when (mode) {
                SoundMode.ORIGINAL -> {
                    mpv.setPropertyString("af", "")
                    mpv.setPropertyString("audio-swresample-o", "")
                    mpv.setPropertyString("audio-channels", "auto-safe")
                }
                else -> {
                    val night = mode == SoundMode.NIGHT
                    mpv.setPropertyString("audio-channels", "stereo")
                    mpv.setPropertyString("audio-swresample-o", if (night) "clev=1.0,slev=0.6,lfe_mix_level=0.1" else "clev=1.0,slev=0.5,lfe_mix_level=0.15")
                    mpv.setPropertyString(
                        "af",
                        if (night) "lavfi=[acompressor=threshold=0.025:ratio=5:attack=5:release=400:makeup=4],lavfi=[alimiter=limit=0.89]"
                        else "lavfi=[acompressor=threshold=0.05:ratio=2.5:attack=15:release=300:makeup=2.2],lavfi=[alimiter=limit=0.89]",
                    )
                }
            }
        }
    }

    /** Picture › Stretch: let the video fill the frame out of shape (the frame itself is sized by the player view). */
    fun setStretch(stretch: Boolean) {
        bg { mpv.setPropertyString("keepaspect", if (stretch) "no" else "yes") }
    }

    /** mpv's own view of what's playing, for the Info panel. */
    fun stats(): List<Pair<String, String>> = runCatching {
        fun s(k: String) = mpv.getPropertyString(k)?.takeIf { it.isNotBlank() && it != "no" && it != "unknown" }
        val hw = s("hwdec-current")
        listOfNotNull(
            s("video-codec")?.let { "Video codec (mpv)" to it },
            "Video decoding" to (hw?.let { "$it (hardware)" } ?: "software"),
            (s("video-params/hw-pixelformat") ?: s("video-params/pixelformat"))?.let { "Pixel format" to it },
            listOfNotNull(s("video-params/primaries"), s("video-params/gamma"), s("video-params/colorlevels")).joinToString(" · ").ifBlank { null }?.let { "Colour (mpv)" to it },
            s("audio-codec")?.let { "Audio codec (mpv)" to it },
            listOfNotNull(s("audio-out-params/format"), s("audio-out-params/hr-channels") ?: s("audio-out-params/channels"), s("audio-out-params/samplerate")?.let { "$it Hz" })
                .joinToString(" · ").ifBlank { null }?.let { "Audio out (mpv)" to it },
            mpv.getPropertyInt("frame-drop-count")?.let { "Dropped frames" to it.toString() },
            mpv.getPropertyDouble("demuxer-cache-duration")?.let { "Buffered ahead" to "%.0f s".format(java.util.Locale.US, it) },
        )
    }.getOrDefault(emptyList())

    /** For the log as playback ends: frames that didn't make it, and how the picture's colours were shown. */
    fun summary(): String = runCatching {
        fun s(k: String) = mpv.getPropertyString(k)?.takeIf { it.isNotBlank() }
        "backup player: ${mpv.getPropertyInt("frame-drop-count") ?: "?"} frames dropped, ${mpv.getPropertyInt("decoder-frame-drop-count") ?: "?"} by the decoder" +
            " · ${s("hwdec-current") ?: "?"} · colours ${s("video-params/gamma") ?: "?"}/${s("video-params/primaries") ?: "?"}, shown as ${s("video-target-params/gamma") ?: "?"}/${s("video-target-params/primaries") ?: "?"}"
    }.getOrDefault("backup player: no figures")

    /** Subtitle text size, times the normal one. */
    fun setSubtitleScale(scale: Float) {
        bg { mpv.setPropertyString("sub-scale", scale.toString()) }
    }

    /** Adds a downloaded subtitle file and shows it (the track list updates by itself). */
    fun addSubtitle(path: String, title: String, lang: String) {
        bg { mpv.command(arrayOf("sub-add", path, "select", title, lang)) }
    }

    // ---------------------------------------------------------------- mpv events

    private fun onEvent(id: Int) {
        if (released) return
        when (id) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> { loaded = true; readTracks() }
            MPVLib.MpvEvent.MPV_EVENT_START_FILE -> { loaded = false }
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                loaded = true
                eof = false
                if (!firstFrame && videoSize.width > 0) { firstFrame = true; newFrame = true }
            }
        }
        updateState()
    }

    private fun onEndFile(reason: Int, code: Int) {
        if (released) return
        when (reason) {
            MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF -> eof = true
            MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR -> {
                // Couldn't open/read the link: a network error, so the reconnect path handles it.
                val ours = if (code == -13) PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                else PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                AppLog.e("mpv", "end of file with error $code")
                error = PlaybackException("mpv error $code", null, ours)
            }
        }
        updateState()
    }

    private fun onDouble(p: String, v: Double) {
        if (released) return
        when (p) {
            "duration" -> durationMs = (v * 1000).toLong()
            "time-pos" -> { lastPosMs = (v * 1000).toLong(); return }
            "demuxer-cache-time" -> { cacheSecs = v; return }
            "width", "height" -> {
                val w = if (p == "width") v.toInt() else videoSize.width
                val h = if (p == "height") v.toInt() else videoSize.height
                videoSize = VideoSize(w.coerceAtLeast(0), h.coerceAtLeast(0))
                if (!firstFrame && loaded && videoSize.width > 0) { firstFrame = true; newFrame = true }
            }
            "track-list/count" -> readTracks()
        }
        updateState()
    }

    private fun onFlag(p: String, v: Boolean) {
        if (released) return
        when (p) {
            "paused-for-cache" -> pausedForCache = v
            "seeking" -> seeking = v
            "eof-reached" -> if (v) eof = true
        }
        buffering = pausedForCache || seeking
        updateState()
    }

    private fun onString(p: String) {
        if (released) return
        if (p == "aid" || p == "sid") readTracks()
        updateState()
    }

    private fun updateState() {
        state = when {
            error != null -> Player.STATE_IDLE
            url == null -> Player.STATE_IDLE
            eof -> Player.STATE_ENDED
            !loaded || buffering -> Player.STATE_BUFFERING
            else -> Player.STATE_READY
        }
        invalidateState()
    }

    // ---------------------------------------------------------------- tracks

    private fun mimeFor(type: String, codec: String): String = when (type) {
        "video" -> when (codec) {
            "h264" -> MimeTypes.VIDEO_H264; "hevc" -> MimeTypes.VIDEO_H265; "av1" -> MimeTypes.VIDEO_AV1
            "vp9" -> MimeTypes.VIDEO_VP9; "vc1" -> MimeTypes.VIDEO_VC1; "mpeg2video" -> MimeTypes.VIDEO_MPEG2
            else -> "video/x-$codec"
        }
        "audio" -> when (codec) {
            "aac" -> MimeTypes.AUDIO_AAC; "ac3" -> MimeTypes.AUDIO_AC3; "eac3" -> MimeTypes.AUDIO_E_AC3
            "truehd" -> MimeTypes.AUDIO_TRUEHD; "dts" -> MimeTypes.AUDIO_DTS; "flac" -> MimeTypes.AUDIO_FLAC
            "opus" -> MimeTypes.AUDIO_OPUS; "mp3" -> MimeTypes.AUDIO_MPEG
            else -> "audio/x-$codec"
        }
        else -> when (codec) {
            "ass", "ssa" -> MimeTypes.TEXT_SSA; "subrip" -> MimeTypes.APPLICATION_SUBRIP
            "hdmv_pgs_subtitle" -> MimeTypes.APPLICATION_PGS; "dvd_subtitle" -> MimeTypes.APPLICATION_VOBSUB
            else -> MimeTypes.TEXT_UNKNOWN
        }
    }

    /** Reads mpv's track list on the mpv thread, then shows it. */
    private fun readTracks() = bg {
        val t = trackList()
        main.post { if (!released) { tracks = t; invalidateState() } }
    }

    /** The file is a Blu-ray disc's: track languages come from the disc ([DiscLanguages]). */
    @Volatile var disc = false

    /**
     * A disc's track languages by [ids] ("audio:2") and codec: by track number when mpv gives it, else in order
     * (mpv lists a TrueHD track's Dolby Digital copy as a track of its own, so that one doesn't count).
     */
    private fun discLanguages(n: Int): Map<Int, String> {
        val streams = if (disc) DiscLanguages.streams() else emptyList()
        if (streams.isEmpty()) return emptyMap()
        val out = mutableMapOf<Int, String>()
        val sound = streams.filter(DiscLanguages::isSound); val text = streams.filterNot(DiscLanguages::isSound)
        var a = -1; var s = -1; var afterTrueHd = false
        for (i in 0 until n) {
            val type = mpv.getPropertyString("track-list/$i/type")
            val codec = mpv.getPropertyString("track-list/$i/codec").orEmpty()
            if (type == "audio") {
                if (!(codec == "ac3" && afterTrueHd)) a++
                afterTrueHd = codec == "truehd"
            } else if (type == "sub") s++
            if (type != "audio" && type != "sub") continue
            val number = mpv.getPropertyInt("track-list/$i/src-id")
            val hit = streams.firstOrNull { it.pid == number } ?: if (type == "audio") sound.getOrNull(a) else text.getOrNull(s)
            hit?.let { out[i] = it.language }
        }
        return out
    }

    private fun trackList(): Tracks {
        val n = mpv.getPropertyInt("track-list/count") ?: 0
        val languages = discLanguages(n)
        val groups = ImmutableList.builder<Tracks.Group>()
        for (i in 0 until n) {
            fun s(k: String) = mpv.getPropertyString("track-list/$i/$k")
            val type = s("type") ?: continue
            if (type != "video" && type != "audio" && type != "sub") continue
            val id = mpv.getPropertyInt("track-list/$i/id") ?: continue
            val codec = s("codec").orEmpty()
            val flags = (if (mpv.getPropertyBoolean("track-list/$i/default") == true) C.SELECTION_FLAG_DEFAULT else 0) or
                (if (mpv.getPropertyBoolean("track-list/$i/forced") == true) C.SELECTION_FLAG_FORCED else 0)
            val f = Format.Builder()
                .setId("$type:$id")
                .setSampleMimeType(mimeFor(type, codec))
                .setCodecs(codec)
                .setLanguage(s("lang") ?: languages[i])
                .setLabel(s("title"))
                .setSelectionFlags(flags)
                .apply {
                    mpv.getPropertyInt("track-list/$i/demux-channel-count")?.let { setChannelCount(it) }
                    mpv.getPropertyInt("track-list/$i/demux-w")?.let { setWidth(it) }
                    mpv.getPropertyInt("track-list/$i/demux-h")?.let { setHeight(it) }
                    mpv.getPropertyDouble("track-list/$i/demux-fps")?.let { setFrameRate(it.toFloat()) }
                }
                .build()
            val selected = mpv.getPropertyBoolean("track-list/$i/selected") == true
            groups.add(Tracks.Group(TrackGroup("$type:$id", f), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(selected)))
        }
        return Tracks(groups.build())
    }

    /** Preferred languages from the track settings, as mpv options for the next file. */
    private fun applyLanguages() {
        val alang = params.preferredAudioLanguages.joinToString(",")
        val subsOff = params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val forcedIgnored = params.ignoredTextSelectionFlags and C.SELECTION_FLAG_FORCED != 0
        val slang = if (subsOff) "" else params.preferredTextLanguages.joinToString(",")
        bg {
            mpv.setPropertyString("alang", alang)
            mpv.setPropertyString("slang", slang)
            mpv.setPropertyString("subs-fallback-forced", if (forcedIgnored) "no" else "always")
        }
    }

    // ---------------------------------------------------------------- Player

    override fun getState(): State {
        val commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD, Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_TRACKS, Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
            Player.COMMAND_SET_SPEED_AND_PITCH, Player.COMMAND_SET_VIDEO_SURFACE, Player.COMMAND_GET_METADATA,
        ).build()
        val item = MediaItemData.Builder("mpv")
            .setMediaItem(mediaItem)
            .setTracks(tracks)
            .setIsSeekable(true)
            .setDurationUs(if (durationMs > 0) durationMs * 1000 else C.TIME_UNSET)
            .build()
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (url == null) Player.STATE_IDLE else state)
            .setPlayerError(error)
            .setPlaylist(listOf(item))
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs { lastPosMs }
            .setContentBufferedPositionMs { (lastPosMs + (cacheSecs * 1000).toLong()).coerceAtLeast(lastPosMs) }
            .setTotalBufferedDurationMs { (cacheSecs * 1000).toLong().coerceAtLeast(0) }
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .setTrackSelectionParameters(params)
            .setPlaybackParameters(PlaybackParameters(speed))
            .setVideoSize(videoSize)
            .setNewlyRenderedFirstFrame(newFrame.also { newFrame = false })
            .build()
    }

    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReady = playWhenReady
        bg { mpv.setPropertyBoolean("pause", !playWhenReady) }
        return done()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        // After an error: load the same link again from where it stopped.
        val u = url
        if (u != null && (error != null || !loaded)) load(u, lastPosMs)
        return done()
    }

    override fun handleStop(): ListenableFuture<*> {
        bg { mpv.command(arrayOf("stop")) }
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        if (!released) {
            surfaceView?.holder?.removeCallback(holderCallback)
            if (surface != null) detach()
            released = true
            // mpv shuts down on its own thread; nothing waits for it.
            runCatching {
                worker.execute {
                    destroyed = true
                    runCatching { mpv.destroy() }
                }
                worker.shutdown()
            }
        }
        return done()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (!released && positionMs != C.TIME_UNSET) {
            lastPosMs = positionMs
            eof = false
            val to = "%.3f".format(java.util.Locale.US, positionMs / 1000.0)
            bg { mpv.command(arrayOf("seek", to, "absolute")) }
        }
        return done()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        speed = playbackParameters.speed
        val sp = speed.toDouble()
        bg { mpv.setPropertyDouble("speed", sp) }
        return done()
    }

    override fun handleSetTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters): ListenableFuture<*> {
        params = trackSelectionParameters
        if (released) return done()
        // A track picked in the panel: its Format id is "audio:3" / "sub:2".
        val picks = params.overrides.values.mapNotNull { o ->
            val id = o.mediaTrackGroup.getFormat(0).id ?: return@mapNotNull null
            id.split(':').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
        }
        val subsOff = params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        bg {
            for ((type, n) in picks) when (type) {
                "audio" -> mpv.setPropertyString("aid", n)
                "sub" -> mpv.setPropertyString("sid", n)
            }
            if (subsOff) mpv.setPropertyString("sid", "no")
        }
        if (!loaded) applyLanguages()
        return done()
    }

    // ---------------------------------------------------------------- video surface

    private val holderCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = attach(holder.surface)
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            bg { mpv.setPropertyString("android-surface-size", "${width}x$height") }
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) = detach()
    }

    private fun attach(s: Surface) {
        if (released) return
        surface = s
        bg {
            mpv.attachSurface(s)
            mpv.setOptionString("force-window", "yes")
            mpv.setPropertyString("vo", "gpu")
        }
    }

    /**
     * Stops drawing before the surface goes away. Waits for the mpv thread (it must be done before
     * Android takes the surface), but never more than 2 seconds.
     */
    private fun detach() {
        if (released) return
        surface = null
        val done = java.util.concurrent.CountDownLatch(1)
        bg {
            mpv.setPropertyString("vo", "null")
            mpv.setOptionString("force-window", "no")
            mpv.detachSurface()
            done.countDown()
        }
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
    }

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> {
        when (videoOutput) {
            is SurfaceView -> {
                surfaceView?.holder?.removeCallback(holderCallback)
                surfaceView = videoOutput
                videoOutput.holder.addCallback(holderCallback)
                if (videoOutput.holder.surface?.isValid == true) attach(videoOutput.holder.surface)
            }
            is SurfaceHolder -> {
                videoOutput.addCallback(holderCallback)
                if (videoOutput.surface?.isValid == true) attach(videoOutput.surface)
            }
            is Surface -> attach(videoOutput)
        }
        return done()
    }

    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> {
        surfaceView?.holder?.removeCallback(holderCallback)
        surfaceView = null
        if (surface != null) detach()
        return done()
    }
}
