package com.adamsbuilds.valflix

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ImageResult
import coil.request.SuccessResult
import com.adamsbuilds.valflix.tmdb.CastMember
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.SeasonInfo
import com.adamsbuilds.valflix.tmdb.Shelf
import com.adamsbuilds.valflix.ui.DetailsContent
import com.adamsbuilds.valflix.ui.HeroInfo
import com.adamsbuilds.valflix.ui.HomeLayout
import com.adamsbuilds.valflix.ui.LocalNav
import com.adamsbuilds.valflix.ui.Nav
import com.adamsbuilds.valflix.ui.Screen
import com.adamsbuilds.valflix.ui.SettingsTab
import com.adamsbuilds.valflix.ui.TabClock
import com.adamsbuilds.valflix.ui.TopTabs
import com.adamsbuilds.valflix.ui.ValFlixTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/** Stand-in artwork: a colour gradient per URL, so layouts can be judged with "images" in place. */
private class FakeImages : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val url = chain.request.data.toString()
        val poster = url.contains("/p")
        val w = if (poster) 300 else 533
        val h = if (poster) 450 else 300
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val hue = (url.hashCode() and 0x7fffffff) % 360
        val a = android.graphics.Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.55f, 0.85f))
        val b = android.graphics.Color.HSVToColor(floatArrayOf(((hue + 60) % 360).toFloat(), 0.7f, 0.35f))
        Canvas(bmp).drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply {
            shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), a, b, Shader.TileMode.CLAMP)
        })
        return SuccessResult(BitmapDrawable(chain.request.context.resources, bmp), chain.request, DataSource.MEMORY)
    }
}

object Fake {
    private val titles = listOf(
        "The Long Voyage", "Northern Lights", "Glass Harbor", "Midnight Circuit", "Ironwood",
        "The Quiet Year", "Red Planet Blues", "Cinder & Ash", "Paper Kingdoms", "Low Tide",
        "Afterglow", "The Cartographer",
    )
    fun items(type: MediaType, offset: Int = 0) = titles.mapIndexed { i, t ->
        MediaItem(
            type, 1000 + offset + i, t,
            overview = "A weary captain leads a fractured crew across an unforgiving sea, chasing a rumor of home " +
                "while old loyalties fray and the storm behind them gathers strength. Every port asks a price.",
            posterPath = "/p$offset$i.jpg", backdropPath = "/b$offset$i.jpg", year = "2026", rating = 7.8,
        )
    }
    val shelves = listOf(
        Shelf("Continue Watching", items(MediaType.TV, 60).mapIndexed { i, m ->
            m.copy(subtitle = "S${1 + i % 3} E${2 + i}", progress = if (i % 2 == 0) 0.35f + i * 0.05f else null)
        }, landscape = true),
        Shelf("Trending This Week", items(MediaType.MOVIE, 0)),
        Shelf("Popular Shows", items(MediaType.TV, 20)),
        Shelf("In Theaters", items(MediaType.MOVIE, 40)),
    )
    fun details(type: MediaType) = Details(
        item = items(type).first(),
        imdbId = "tt0000001", runtime = 173,
        genres = listOf("Adventure", "Action"), logoPath = null,
        tagline = "Defy the gods.", certification = "R", trailerKey = "abc",
        seasons = if (type == MediaType.TV) (1..3).map { SeasonInfo(it, "Season $it", 8, null) } else emptyList(),
        cast = (1..10).map { CastMember("Actor Name $it", "Character $it", "/c$it.jpg") },
        recommendations = items(type, 60), status = "Released",
    )
    val episodes = (1..8).map {
        Episode(1, it, "Episode Title Number $it", "Something happens that changes everything for the crew.", "/s$it.jpg", "2026-01-0$it", 66)
    }
}

/** Draws the activity's whole window into a PNG (Robolectric can't do captureToImage). */
fun saveWindow(compose: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>, name: String) {
    compose.waitForIdle()
    compose.mainClock.advanceTimeBy(1500)
    compose.waitForIdle()
    compose.runOnIdle {
        val v = compose.activity.window.decorView
        val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        val dir = File("build/screens").apply { mkdirs() }
        FileOutputStream(File(dir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
class ScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<ValFlixApp>()
        Coil.setImageLoader(ImageLoader.Builder(ctx).components { add(FakeImages()) }.build())
        ctx.graph.prefs.set("ui.posters", false)
        ctx.graph.prefs.set("ui.card_big", false)
        // Watched / in-progress examples: second movie watched, third half way; S1E1 watched, S1E2 at 40%.
        val p = ctx.graph.prefs
        p.saveProgress(p.progressKey(1001, null, null), 98_000, 100_000, "")
        p.saveProgress(p.progressKey(1002, null, null), 50_000, 100_000, "")
        p.saveProgress(p.progressKey(1000, 1, 1), 99_000, 100_000, "")
        p.saveProgress(p.progressKey(1000, 1, 2), 40_000, 100_000, "")
    }

    private fun shot(name: String, focus: FocusRequester? = null, content: @Composable () -> Unit) {
        compose.setContent {
            ValFlixTheme(forceTv = true) {
                CompositionLocalProvider(LocalNav provides Nav(remember { mutableStateListOf<Screen>(Screen.Main) })) {
                    val input = LocalInputModeManager.current
                    LaunchedEffect(Unit) {
                        input.requestInputMode(InputMode.Keyboard)
                        kotlinx.coroutines.delay(400)
                        runCatching { focus?.requestFocus() }
                    }
                    content()
                }
            }
        }
        saveWindow(compose, name)
    }

    private fun osdShot(name: String, setup: (com.adamsbuilds.valflix.player.OsdState) -> Unit) {
        val st = com.adamsbuilds.valflix.player.OsdState().apply {
            title = "Fake Show"; subtitle = "S1 E2  ·  The Second One"
            duration = 2_700_000; position = 1_000_000; buffered = 1_300_000; playing = true; buffering = false
            buttons = com.adamsbuilds.valflix.player.OsdButton.entries.toList()
        }
        setup(st)
        val act = com.adamsbuilds.valflix.player.OsdActions({}, {}, { _, _ -> }, {}, {}, { _, _ -> }, {}, {}, {}, {})
        shot(name) {
            Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF2A3A4A))) {
                com.adamsbuilds.valflix.player.PlayerOverlay(st, act)
            }
        }
    }

    @Test fun osdSeek() = osdShot("osd_01_seek") { it.visible = true; it.scrubTo = 1_400_000 }
    @Test fun osdButtons() = osdShot("osd_02_buttons") { it.visible = true; it.zone = com.adamsbuilds.valflix.player.Zone.BUTTONS; it.button = 2 }
    @Test fun osdSkip() = osdShot("osd_03_skip") { it.skipLabel = "Skip Intro" }
    @Test fun osdNotice() = osdShot("osd_07_notice") { it.notice = "No English audio in this file" }
    @Test fun osdShown() = osdShot("osd_08_shown") {
        it.visible = true
        it.zone = com.adamsbuilds.valflix.player.Zone.BUTTONS
        it.buttons = listOf(com.adamsbuilds.valflix.player.OsdButton.PLAY, com.adamsbuilds.valflix.player.OsdButton.EPISODES, com.adamsbuilds.valflix.player.OsdButton.SOURCES, com.adamsbuilds.valflix.player.OsdButton.AUDIO, com.adamsbuilds.valflix.player.OsdButton.SUBS, com.adamsbuilds.valflix.player.OsdButton.VIDEO)
        it.button = 2
    }
    private fun phoneOsd(st: com.adamsbuilds.valflix.player.OsdState) {
        st.visible = true
        st.touch = true
        st.buttons = listOf(com.adamsbuilds.valflix.player.OsdButton.PLAY, com.adamsbuilds.valflix.player.OsdButton.EPISODES, com.adamsbuilds.valflix.player.OsdButton.SOURCES, com.adamsbuilds.valflix.player.OsdButton.AUDIO, com.adamsbuilds.valflix.player.OsdButton.SUBS, com.adamsbuilds.valflix.player.OsdButton.VIDEO, com.adamsbuilds.valflix.player.OsdButton.NEXT)
    }
    /** Pixel 7a sideways: Info in the top bar, the bottom row labelled. */
    @Config(sdk = [34], qualifiers = "w914dp-h411dp-xxhdpi")
    @Test fun osdPhone() = osdShot("osd_12_phone") { phoneOsd(it) }
    /** Too narrow for the labels (portrait): the bottom row drops to icons. */
    @Config(sdk = [34], qualifiers = "w411dp-h914dp-xxhdpi")
    @Test fun osdPhoneNarrow() = osdShot("osd_13_phone_narrow") { phoneOsd(it) }

    @Test fun osdInfo() = osdShot("osd_11_info") {
        it.infoOpen = true
        it.info = listOf(
            com.adamsbuilds.valflix.player.InfoSection("File", listOf("Release" to "The.Long.Voyage.S01E03.2160p.WEB-DL.DDP5.1.Atmos.DV.HDR.H.265-GRP", "Size" to "14.20 GB", "Found by" to "Add-on", "Through" to "Real-Debrid", "Container" to "Matroska (MKV)", "Length" to "52:10", "Overall bitrate" to "36.3 Mb/s")),
            com.adamsbuilds.valflix.player.InfoSection("Video", listOf("Codec" to "Dolby Vision profile 8, level 6 (HEVC)", "Resolution" to "3840 × 2160", "Frame rate" to "23.976 fps", "Dynamic range" to "Dolby Vision with HDR10 (PQ) base", "Colour" to "BT.2020 · PQ · limited range", "Bit depth" to "10-bit", "Decoder" to "OMX.amlogic.hevc.decoder.awesome2 (hardware)", "Dropped frames" to "0 of 21344")),
            com.adamsbuilds.valflix.player.InfoSection("Audio", listOf("Codec" to "Dolby Digital Plus with Atmos (E-AC3 JOC)", "Channels" to "5.1", "Sample rate" to "48000 Hz", "Bitrate" to "768 kb/s", "Output" to "5.1 at 48000 Hz, passed through as DD+")),
        )
    }
    @Test fun osdSources() = osdShot("osd_09_sources") {
        it.sourcesOpen = true
        it.srcList = listOf(
            com.adamsbuilds.valflix.player.SourceOption("The.Long.Voyage.S01E03.2160p.WEB-DL.DDP5.1.Atmos.DV.HDR.H.265-GRP", "4K  ·  14.2 GB  ·  DV HDR HEVC ATMOS  ·  Real-Debrid", true),
            com.adamsbuilds.valflix.player.SourceOption("The.Long.Voyage.S01E03.1080p.WEB.h264-GRP", "1080p  ·  3.1 GB  ·  AVC WEB  ·  TorBox", false),
            com.adamsbuilds.valflix.player.SourceOption("The.Long.Voyage.S01E03.720p.WEBRip.x264", "720p  ·  1.2 GB  ·  AVC  ·  Premiumize", false),
        )
        it.srcIndex = 1
        it.srcBusy = 1
    }
    @Test fun osdSkipTimer() = osdShot("osd_10_skip_timer") { it.skipLabel = "Skip Intro"; it.skipProgress = 0.6f }

    private val nextEp = com.adamsbuilds.valflix.tmdb.Episode(1, 3, "The Third One", "", null, "2026-01-01", 45)
    @Test fun osdStillWatching() = osdShot("osd_14_still_watching") { it.stillWatching = nextEp }
    @Config(sdk = [34], qualifiers = "w914dp-h411dp-xxhdpi")
    @Test fun osdStillWatchingPhone() = osdShot("osd_15_still_watching_phone") { it.touch = true; it.stillWatching = nextEp }
    @Config(sdk = [34], qualifiers = "w914dp-h411dp-xxhdpi")
    @Test fun osdCastList() = osdShot("osd_16_cast_list") {
        it.touch = true
        it.castOpen = true
        it.castSearching = true
        it.castDevices = listOf(
            com.adamsbuilds.valflix.cast.CastDevice("roku:1", "Bedroom Roku", com.adamsbuilds.valflix.cast.CastKind.ROKU, "", manufacturer = "Roku"),
            com.adamsbuilds.valflix.cast.CastDevice("dlna:1", "Living Room TV", com.adamsbuilds.valflix.cast.CastKind.DLNA, "", manufacturer = "Sony Corporation"),
            com.adamsbuilds.valflix.cast.CastDevice("cast:1", "Kitchen display", com.adamsbuilds.valflix.cast.CastKind.CHROMECAST, "", manufacturer = "Google Cast"),
        )
    }
    @Config(sdk = [34], qualifiers = "w914dp-h411dp-xxhdpi")
    @Test fun osdCasting() = osdShot("osd_17_casting") {
        it.touch = true
        it.casting = com.adamsbuilds.valflix.cast.CastDevice("dlna:1", "Living Room TV", com.adamsbuilds.valflix.cast.CastKind.DLNA, "")
        it.castPos = 1_250_000; it.castDur = 2_700_000; it.castPlaying = true
    }
    @Config(sdk = [34], qualifiers = "w914dp-h411dp-xxhdpi")
    @Test fun osdPhoneTopBar() = osdShot("osd_18_phone_cast_button") { phoneOsd(it) }

    @Test fun animeAudioNames() {
        val names = listOf(
            "[SubsPlease] Frieren - 12 (1080p) [ABCD1234].mkv",
            "Frieren.S01E12.1080p.WEB-DL.Dual.Audio.AAC.x264",
            "[Judas] Frieren - S01E12 [1080p][HEVC x265 10bit][Dual-Audio][Multi-Subs]",
            "Frieren S01E12 1080p English Dub WEB-DL",
            "Frieren.S01E12.DUBBED.1080p.WEB",
            "Frieren S01E12 Multi-Audio 1080p",
            "Dubai.Bling.S01E01.1080p",
        )
        val out = StringBuilder()
        names.forEach { n ->
            out.append(n).append("  ->  ").append(com.adamsbuilds.valflix.scrape.AnimeAudio.kind(n) ?: "-")
                .append("  dub rank ").append(com.adamsbuilds.valflix.scrape.AnimeAudio.rank(n, "dub"))
                .append("  sub rank ").append(com.adamsbuilds.valflix.scrape.AnimeAudio.rank(n, "sub")).append('\n')
        }
        File("build/screens").apply { mkdirs() }.resolve("anime_audio.txt").writeText(out.toString())
        org.junit.Assert.assertEquals("DUAL", com.adamsbuilds.valflix.scrape.AnimeAudio.kind(names[1]))
        org.junit.Assert.assertEquals("DUB", com.adamsbuilds.valflix.scrape.AnimeAudio.kind(names[3]))
        org.junit.Assert.assertEquals(null, com.adamsbuilds.valflix.scrape.AnimeAudio.kind(names[0]))
        org.junit.Assert.assertEquals(null, com.adamsbuilds.valflix.scrape.AnimeAudio.kind(names[6]))
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun compressedSsaSubtitles() {
        // An MKV subtitle line the way the player hands it over: its timing prefix, then the zlib-packed line.
        val format = androidx.media3.common.Format.Builder()
            .setSampleMimeType(androidx.media3.common.MimeTypes.TEXT_SSA)
            .setInitializationData(listOf(
                "Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text".toByteArray(),
                "[Script Info]\nScriptType: v4.00+\n\n[V4+ Styles]\nFormat: Name, Fontname, Fontsize\nStyle: Default,Arial,20\n".toByteArray(),
            ))
            .build()
        val parser = com.adamsbuilds.valflix.player.SafeSubtitleParserFactory().create(format)
        val raw = "0,0,Default,,0,0,0,,Hello from a packed line".toByteArray()
        val packed = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.DeflaterOutputStream(out).use { it.write(raw) }
        }.toByteArray()
        val sample = "Dialogue: 0:00:00:00,0:00:05:63,".toByteArray() + packed
        val cues = mutableListOf<androidx.media3.extractor.text.CuesWithTiming>()
        parser.parse(sample, androidx.media3.extractor.text.SubtitleParser.OutputOptions.allCues()) { cues += it }
        val text = cues.flatMap { it.cues }.joinToString(" | ") { it.text.toString() }
        // Garbage must not throw either.
        parser.parse("Dialogue: 0:00:00:00,0:00:01:00,\u0078\u009c\u0001garbage".toByteArray(), androidx.media3.extractor.text.SubtitleParser.OutputOptions.allCues()) { }
        File("build/screens").apply { mkdirs() }.resolve("subs_unpack.txt").writeText("cues: $text\n")
        org.junit.Assert.assertTrue(text, text.contains("Hello from a packed line"))
    }

    @Test fun playbackFallbacks() {
        val A = org.junit.Assert::class
        val C = com.adamsbuilds.valflix.player.Codecs
        val out = StringBuilder()
        // Release names: 10-bit H.264 and AV1 are spotted; HEVC 10-bit is not 10-bit H.264.
        listOf(
            "[NH] Goblin Slayer S01 (BD 1080p x264 10-bit FLAC) [Dual-Audio]" to true,
            "[Group] Show - 01 [Hi10P 1080p]" to true,
            "Goblin.Slayer.S01.1080p.Blu-Ray.10-Bit.Dual-Audio.TrueHD.x265-iAHD" to false,
            "[LazyRemux] Goblin Slayer Season 1 (BD Remux 1080p x264 8-bit FLAC)" to false,
        ).forEach { (n, want) -> out.appendLine("hi10 ${C.isHi10(n)} · $n"); org.junit.Assert.assertEquals(n, want, C.isHi10(n)) }
        org.junit.Assert.assertTrue(C.isAv1("Movie.2024.2160p.WEB-DL.AV1.Opus"))
        out.appendLine("4K AV1 reason here: ${C.unsupportedReason("Movie.2024.2160p.WEB-DL.AV1.Opus")}")
        out.appendLine("10-bit H.264 reason here: ${C.unsupportedReason("[NH] Show (BD 1080p x264 10-bit FLAC)")}")
        // The audio failure from the Sony log (a FLAC frame too big, thrown in DefaultAudioSink) counts as audio.
        val inner = IllegalArgumentException().apply {
            stackTrace = arrayOf(StackTraceElement("androidx.media3.exoplayer.audio.DefaultAudioSink", "handleBuffer", "DefaultAudioSink.java", 896))
        }
        val runtime = androidx.media3.exoplayer.ExoPlaybackException.createForUnexpected(RuntimeException(inner), androidx.media3.common.PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
        val D = com.adamsbuilds.valflix.player.AudioDecoders
        org.junit.Assert.assertEquals("audio/flac", D.failedAudio(runtime, "audio/flac"))
        // A video failure doesn't.
        val videoInner = IllegalStateException().apply {
            stackTrace = arrayOf(StackTraceElement("androidx.media3.exoplayer.video.MediaCodecVideoRenderer", "render", "x", 1))
        }
        val video = androidx.media3.exoplayer.ExoPlaybackException.createForUnexpected(RuntimeException(videoInner), androidx.media3.common.PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
        org.junit.Assert.assertNull(D.failedAudio(video, "audio/flac"))
        // Network errors are left to the reconnect path.
        val net = androidx.media3.exoplayer.ExoPlaybackException.createForSource(java.io.IOException("x"), androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        org.junit.Assert.assertNull(D.failedAudio(net, "audio/flac"))
        // Skipping the TV's decoder for a format leaves other formats alone.
        D.reset("device")
        D.avoidDevice += "audio/flac"
        org.junit.Assert.assertTrue(D.selector.getDecoderInfos("audio/flac", false, false).isEmpty())
        out.appendLine("flac decoders when avoided: ${D.selector.getDecoderInfos("audio/flac", false, false).size}")
        D.reset("device")
        // The SHIELD's 4K60 HEVC (past the decoder's stated level) still goes to the TV's decoder;
        // no decoder at all, or 10-bit H.264 on a TV without it, goes to the backup player.
        fun fmt(mime: String, codecs: String) = androidx.media3.common.Format.Builder().setSampleMimeType(mime).setCodecs(codecs).setWidth(3840).setHeight(1600).build()
        org.junit.Assert.assertFalse(C.videoUnplayable(listOf(androidx.media3.common.C.FORMAT_EXCEEDS_CAPABILITIES to fmt("video/hevc", "hvc1.1.6.H156.B0"))))
        org.junit.Assert.assertFalse(C.videoUnplayable(listOf(androidx.media3.common.C.FORMAT_HANDLED to fmt("video/hevc", "hvc1.2.4.L153.B0"))))
        org.junit.Assert.assertTrue(C.videoUnplayable(listOf(androidx.media3.common.C.FORMAT_UNSUPPORTED_SUBTYPE to fmt("video/av01", "av01.0.13M.10"))))
        org.junit.Assert.assertTrue(C.videoUnplayable(listOf(androidx.media3.common.C.FORMAT_EXCEEDS_CAPABILITIES to fmt("video/avc", "avc1.6E0034"))))
        org.junit.Assert.assertFalse(C.videoUnplayable(listOf(androidx.media3.common.C.FORMAT_EXCEEDS_CAPABILITIES to fmt("video/avc", "avc1.640029"))))
        // Full Blu-ray discs (from the Odyssey log) are spotted; remuxes, encodes and season packs are not.
        listOf(
            "The.Odyssey.2026.USA.UHD.Blu-ray.2160p.HDR.HEVC.DTS-HD.MA.5.1-sh" to true,
            "The.Odyssey.2026.COMPLETE.UHD.BLURAY-SURCODE" to true,
            "The.Odyssey.2026.2160p.USA.UHD.Blu-ray.HDR.HEVC.DTS-HD.MA.5.1-TMT" to true,
            "Movie.2024.BD50.AVC.DTS-HD" to true,
            "The.Odyssey.2026.2160p.Hybrid.UHD.BluRay.REMUX.DV.HDR10+.MULTi[Ben The Men].mkv" to false,
            "Breaking.Bad.COMPLETE.SERIES.1080p.BluRay.x264-ROVERS" to false,
            "Spider-Man.Brand.New.Day.2026.2160p.IMAX.UHDRemux.HYBRID.HDR.DV-TheEqualizer.mkv" to false,
            "Movie.2024.1080p.Blu-ray.Remux.AVC.DTS-HD.MA" to false,
        ).forEach { (n, want) -> out.appendLine("disc ${C.isFullDisc(n)} · $n"); org.junit.Assert.assertEquals(n, want, C.isFullDisc(n)) }
        out.appendLine("4K60 HEVC past the level: backup player? ${C.videoUnplayable(listOf(androidx.media3.common.C.FORMAT_EXCEEDS_CAPABILITIES to fmt("video/hevc", "hvc1.1.6.H156.B0")))}")
        File("build/screens").apply { mkdirs() }.resolve("fallbacks.txt").writeText(out.toString())
    }

    @Test fun bufferSizes() {
        val B = com.adamsbuilds.valflix.player.PlayerBuffer
        org.junit.Assert.assertNull("Standard keeps the player's own buffer", B.loadControl("standard"))
        org.junit.Assert.assertNull(B.loadControl(""))
        val large = B.loadControl("large")!!
        val xl = B.loadControl("xl")!!
        File("build/screens").apply { mkdirs() }.resolve("buffer.txt").writeText(
            "heap ${Runtime.getRuntime().maxMemory() / (1024 * 1024)} MB · large ${large.javaClass.simpleName} · xl ${xl.javaClass.simpleName}\n"
        )
    }

    @Test fun seasonMenu() {
        com.adamsbuilds.valflix.ui.CardMenu.openSeason(Fake.details(MediaType.TV).item, 2)
        shot("menu_season") { com.adamsbuilds.valflix.ui.CardMenuHost() }
        com.adamsbuilds.valflix.ui.CardMenu.close()
    }

    @Test fun listTileMenu() {
        com.adamsbuilds.valflix.ui.CardMenu.openList(com.adamsbuilds.valflix.accounts.TraktList("Best of A24", "someone", "Someone", "123", 88, 412, ""))
        shot("menu_list_tile") { com.adamsbuilds.valflix.ui.CardMenuHost() }
        com.adamsbuilds.valflix.ui.CardMenu.close()
    }

    @Test fun directCardMenu() {
        com.adamsbuilds.valflix.ui.CardMenu.open(Fake.details(MediaType.TV).item.copy(subtitle = "S1 E3"), context = com.adamsbuilds.valflix.ui.CardContext(direct = true))
        shot("menu_direct_card") { com.adamsbuilds.valflix.ui.CardMenuHost() }
        com.adamsbuilds.valflix.ui.CardMenu.close()
    }
    @Test fun osdNext() = osdShot("osd_04_next") { it.nextCard = Fake.episodes[2]; it.nextCountdown = 6; it.nextTotal = 10 }
    @Test fun osdTracks() = osdShot("osd_05_tracks") {
        it.visible = true; it.tracksOpen = true; it.trackColumn = 1; it.trackRow = 1
        it.audio = listOf(
            com.adamsbuilds.valflix.player.TrackOption("English", "Dolby Digital+  ·  5.1", 0, 0, true),
            com.adamsbuilds.valflix.player.TrackOption("Japanese", "AAC  ·  Stereo", 1, 0, false),
        )
        it.subs = listOf(
            com.adamsbuilds.valflix.player.TrackOption("Off", "", -1, -1, false),
            com.adamsbuilds.valflix.player.TrackOption("English", "Forced", 2, 0, true),
            com.adamsbuilds.valflix.player.TrackOption("English", "SDH", 2, 1, false),
        )
        it.playback = listOf(
            com.adamsbuilds.valflix.player.TrackOption("0.75×", "Speed", -11, 0, false),
            com.adamsbuilds.valflix.player.TrackOption("Normal speed", "", -12, 0, true),
            com.adamsbuilds.valflix.player.TrackOption("1.25×", "", -13, 0, false),
            com.adamsbuilds.valflix.player.TrackOption("Sound earlier", "−50 ms  ·  Sound later by 100 ms", -20, 0, false),
            com.adamsbuilds.valflix.player.TrackOption("Sound later", "+50 ms  ·  Sound later by 100 ms", -21, 0, false),
            com.adamsbuilds.valflix.player.TrackOption("Reset audio sync", "Saved for every video", -22, 0, false),
        )
    }

    @Test fun personPage() = shot("person_01") {
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF14141A))) {
            com.adamsbuilds.valflix.ui.PersonContent(
                com.adamsbuilds.valflix.tmdb.Person(
                    1, "Jordan Example", null,
                    "Jordan Example is an actor known for long voyages, quiet years and glass harbors. ".repeat(6),
                    "Acting", "1980-04-12", "", "Portland, Oregon, USA",
                    Fake.items(MediaType.MOVIE), Fake.items(MediaType.TV, 3), emptyList(),
                ),
            ) {}
        }
    }

    @Test
    fun tvSearchProvider() {
        val provider = org.robolectric.Robolectric.buildContentProvider(com.adamsbuilds.valflix.tv.SearchProvider::class.java).create().get()
        val uri = android.net.Uri.parse("content://com.adamsbuilds.valflix.search/search_suggest_query/christmas%20vacation?limit=50")
        val out = StringBuilder()
        provider.query(uri, null, " ?", arrayOf("christmas vacation"), null).use { c ->
            out.appendLine(c.columnNames.joinToString(" | "))
            while (c.moveToNext()) out.appendLine((0 until c.columnCount).joinToString(" | ") { c.getString(it) ?: "null" })
        }
        File("build/screens").apply { mkdirs() }.resolve("tv_search.txt").writeText(out.toString())
    }

    private val sampleLists = listOf(
        com.adamsbuilds.valflix.accounts.TraktList("Christmas Movies", "movistapp", "MOVIST", "1", 50, 481, ""),
        com.adamsbuilds.valflix.accounts.TraktList("Rotten Tomatoes: The Best Christmas Movies Of All Time", "lish408", "LISH", "2", 100, 199, ""),
        com.adamsbuilds.valflix.accounts.TraktList("Christmas Movies", "del74", "Derek", "3", 713, 78, ""),
        com.adamsbuilds.valflix.accounts.TraktList("Hallmark 2024 - Christmas Movies & Shows", "crossover", "Crossover", "4", 54, 60, ""),
        com.adamsbuilds.valflix.accounts.TraktList("Cozy Winter", "me", "me", "5", 12, 0, ""),
    )

    @Test fun searchLandscapeWithLists() = shot("search_lists_landscape") {
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF14141A))) {
            com.adamsbuilds.valflix.ui.MediaGrid(Fake.items(MediaType.MOVIE).take(5), footer = { com.adamsbuilds.valflix.ui.TraktListRow(sampleLists) {} }) {}
        }
    }

    @Test fun homeListRow() = shot("home_list_row") {
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF14141A))) {
            com.adamsbuilds.valflix.ui.ShelfRow("Liked Trakt lists", emptyList(), onClick = {}, lists = sampleLists)
        }
    }

    /** Real sign-in codes from Simkl and PunchPlay with ValFlix's own app ids, and one poll while unapproved. */
    @Test
    fun liveLinking() {
        val prefs = com.adamsbuilds.valflix.core.Prefs(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val tmdb = com.adamsbuilds.valflix.tmdb.Tmdb(prefs)
        val out = StringBuilder()
        kotlinx.coroutines.runBlocking {
            for (svc in listOf<com.adamsbuilds.valflix.accounts.DeviceLinkable>(
                com.adamsbuilds.valflix.accounts.Simkl(prefs, tmdb),
                com.adamsbuilds.valflix.accounts.PunchPlay(prefs, tmdb),
                com.adamsbuilds.valflix.accounts.MdbListAccount(prefs, tmdb),
            )) {
                val code = runCatching { svc.startDeviceLink() }.getOrElse { out.appendLine("${svc.name}: error ${it.message}"); null }
                if (code == null) { out.appendLine("${svc.name}: no code"); continue }
                val poll = runCatching { code.poll() }.getOrElse { null }
                out.appendLine("${svc.name}: code ${code.userCode.length} chars · page ${code.verifyUrl} · qr ${code.qrUrl.replace(code.userCode, "<code>")} · every ${code.intervalSec}s for ${code.expiresInSec}s · first poll $poll ${code.failureReason() ?: ""}")
            }
        }
        out.appendLine(com.adamsbuilds.valflix.core.AppLog.redact(""))
        File("build/screens").apply { mkdirs() }.resolve("linking_live.txt").writeText(out.toString())
    }

    /** The shared next-episode check against real TMDb data: where you'd be after each show's newest aired episode. */
    @Test
    fun liveNextUp() {
        val tmdb = com.adamsbuilds.valflix.tmdb.Tmdb(com.adamsbuilds.valflix.core.Prefs(androidx.test.core.app.ApplicationProvider.getApplicationContext()))
        val out = StringBuilder()
        kotlinx.coroutines.runBlocking {
            for (id in listOf(1396, 1399, 456, 94997, 100088, 66732, 1434, 60625)) {
                val d = runCatching { tmdb.details(MediaType.TV, id) }.getOrNull() ?: run { out.appendLine("$id: no details"); null } ?: continue
                val last = d.lastAired
                out.appendLine("${d.item.title} [${d.status}] last aired ${last?.season}x${last?.episode} ${last?.airDate} · next ${d.nextAiring}")
                val load: suspend (Int) -> List<Episode> = { n -> tmdb.season(id, n) }
                if (last != null) {
                    val p = com.adamsbuilds.valflix.accounts.NextUp.plan(d, com.adamsbuilds.valflix.accounts.NextUp.Position.After(last.season, last.episode), load)
                    out.appendLine("  after newest: ${p.label} · ${p.note} · lands ${p.landOn}")
                    if (last.episode > 1) {
                        val q = com.adamsbuilds.valflix.accounts.NextUp.plan(d, com.adamsbuilds.valflix.accounts.NextUp.Position.After(last.season, last.episode - 1), load)
                        out.appendLine("  one before:   ${q.label} · ${q.note}")
                    }
                }
                val s1 = com.adamsbuilds.valflix.accounts.NextUp.plan(d, com.adamsbuilds.valflix.accounts.NextUp.Position.After(1, d.seasons.firstOrNull { it.number == 1 }?.episodeCount ?: 1), load)
                out.appendLine("  after S1 finale: ${s1.label} · ${s1.note}")
            }
        }
        File("build/screens").apply { mkdirs() }.resolve("nextup_live.txt").writeText(out.toString())
    }

    @Test
    fun liveTraktLists() {
        val trakt = com.adamsbuilds.valflix.accounts.Trakt(com.adamsbuilds.valflix.core.Prefs(androidx.test.core.app.ApplicationProvider.getApplicationContext()))
        val out = StringBuilder()
        kotlinx.coroutines.runBlocking {
            val lists = runCatching { trakt.searchLists("christmas movies") }.getOrElse { out.appendLine("ERR $it"); emptyList() }
            out.appendLine("lists: ${lists.size}")
            lists.take(5).forEach { out.appendLine("  ${it.name} · ${it.userName} (${it.user}/${it.id}) ${it.count} titles ♥${it.likes}") }
            lists.firstOrNull()?.let { l ->
                val items = runCatching { trakt.listItems(l.user, l.id) }.getOrElse { out.appendLine("ERR $it"); emptyList() }
                out.appendLine("items in first: ${items.size} ${items.take(5)}")
            }
            lists.firstOrNull { it.count > 500 }?.let { big ->
                val items = runCatching { trakt.listItems(big.user, big.id) }.getOrElse { out.appendLine("ERR $it"); emptyList() }
                out.appendLine("big list ${big.name} (${big.count} on Trakt): loaded ${items.size}")
            }
        }
        File("build/screens").apply { mkdirs() }.resolve("trakt_lists.txt").writeText(out.toString())
    }

    @Test
    fun redactAndPaste() {
        val sample = listOf(
            "GET https://api.real-debrid.com/rest/1.0/torrents?auth_token=ABC123secret&x=1",
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig",
            "https://user:hunter2@members.easynews.com/dl/file.mkv",
            "{\"access_token\":\"tok-999\",\"refresh_token\":\"ref-888\"}",
            "https://api.themoviedb.org/3/movie/1?api_key=deadbeef",
        ).joinToString("\n")
        val red = com.adamsbuilds.valflix.core.AppLog.redact(sample)
        // (No live upload here: every build would add a log to the drop.)
        File("build/screens").apply { mkdirs() }.resolve("redact_paste.txt").writeText(red + "\n")
    }
    @Test fun osdEpisodes() = osdShot("osd_06_episodes") {
        it.visible = true; it.episodesOpen = true; it.epSeason = 1; it.epSeasons = listOf(1, 2)
        it.epList = Fake.episodes; it.epIndex = 2; it.epCurrent = Fake.episodes[1]
    }

    /** Home with rows that can change, keys, and where focus is ([on]: "row place"; "tabs"; "" on a row still loading). */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    private inner class RowsPage(first: List<Shelf>) {
        var rows by mutableStateOf(first)
        var on = ""
        val fr = FocusRequester()
        val tabs = List(10) { FocusRequester() }
        val k = androidx.compose.ui.input.key.Key
        init {
            compose.setContent {
                ValFlixTheme(forceTv = true) {
                    CompositionLocalProvider(LocalNav provides Nav(remember { mutableStateListOf<Screen>(Screen.Main) })) {
                        val input = LocalInputModeManager.current
                        LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                        Box(Modifier.fillMaxSize()) {
                            HomeLayout(rows, null, null, {}, {}, onFocusAt = { r, i -> on = "$r $i" }, firstFocus = fr)
                            TopTabs(3, focus = tabs, onFocused = { if (it) on = "tabs" }) {}
                        }
                    }
                }
            }
            settle()
        }
        fun settle() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(1200); compose.waitForIdle() }
        fun press(key: androidx.compose.ui.input.key.Key) { compose.onRoot().performKeyInput { pressKey(key) }; settle() }
        fun fill(to: List<Shelf>) { compose.runOnIdle { rows = to }; settle() }
        fun focus(f: FocusRequester) { compose.runOnIdle { f.requestFocus() }; settle() }
        fun bounds() = compose.onNode(androidx.compose.ui.test.isFocused()).fetchSemanticsNode().boundsInRoot
    }
    private fun place(title: String) = Shelf(title, emptyList(), waiting = true)

    /** You start on a row that's still loading; when its cards come in you're on the first. */
    @Test fun settingsHomeLandsOnALoadingRow() {
        val p = RowsPage(Fake.shelves.map { place(it.title) })
        p.focus(p.fr)
        saveWindow(compose, "home_rows_loading")
        val at = p.bounds()
        // The others come in first: nothing moves.
        p.fill(listOf(place("Continue Watching")) + Fake.shelves.drop(1))
        saveWindow(compose, "home_first_row_late")
        org.junit.Assert.assertEquals("", p.on)
        org.junit.Assert.assertEquals(at, p.bounds())
        p.fill(Fake.shelves)
        org.junit.Assert.assertEquals("Continue Watching 0", p.on)
        org.junit.Assert.assertEquals(at.top, p.bounds().top, 3f)
        p.press(p.k.DirectionRight)
        org.junit.Assert.assertEquals("Continue Watching 1", p.on)
    }

    /** You went on to another row while the first was loading: the card you're on keeps focus and stays where it is. */
    @Test fun settingsHomeFirstRowLate() {
        val p = RowsPage(listOf(place("Continue Watching")) + Fake.shelves.drop(1))
        p.focus(p.fr)
        p.press(p.k.DirectionDown)
        org.junit.Assert.assertEquals("Trending This Week 0", p.on)
        p.press(p.k.DirectionRight)
        val at = p.bounds().top
        p.fill(Fake.shelves)
        org.junit.Assert.assertEquals("the card you're on keeps focus", "Trending This Week 1", p.on)
        org.junit.Assert.assertEquals("and doesn't move", at, p.bounds().top, 2f)
        p.press(p.k.DirectionUp)
        org.junit.Assert.assertEquals("Continue Watching 0", p.on)
        p.press(p.k.DirectionUp)
        org.junit.Assert.assertEquals("tabs", p.on)
    }

    /** Up into a row that's still loading and back, and nothing pulls you away from where you went. */
    @Test fun settingsHomeUpToALoadingRow() {
        val p = RowsPage(listOf(place("Continue Watching")) + Fake.shelves.drop(1))
        p.focus(p.fr)
        p.press(p.k.DirectionDown); p.press(p.k.DirectionUp)
        p.press(p.k.DirectionUp)
        org.junit.Assert.assertEquals("tabs", p.on)
        p.fill(Fake.shelves)
        org.junit.Assert.assertEquals("on the tabs you stay there", "tabs", p.on)
    }

    /** Nothing came for the row you're on: it goes, and you're on the one now in its place. */
    @Test fun settingsHomeFirstRowNeverCame() {
        val p = RowsPage(listOf(place("Continue Watching")) + Fake.shelves.drop(1))
        p.focus(p.fr)
        p.fill(Fake.shelves.drop(1))
        org.junit.Assert.assertEquals("Trending This Week 0", p.on)
        p.press(p.k.DirectionDown)
        org.junit.Assert.assertTrue(p.on, p.on.startsWith("Popular Shows"))
    }

    /** The same with you on a row further down. */
    @Test fun settingsHomeFirstRowNeverCameBelow() {
        val p = RowsPage(listOf(place("Continue Watching")) + Fake.shelves.drop(1))
        p.focus(p.fr); p.press(p.k.DirectionDown); p.press(p.k.DirectionRight)
        p.fill(Fake.shelves.drop(1))
        org.junit.Assert.assertEquals("Trending This Week 1", p.on)
        p.press(p.k.DirectionRight)
        org.junit.Assert.assertEquals("Trending This Week 2", p.on)
    }

    /** Down from a tab goes to the first row, also when that has one card, far from under the tab, or is still loading. */
    @Test fun settingsHomeDownFromTheTabs() {
        val short = Fake.shelves[0].copy(items = Fake.shelves[0].items.take(1))
        val p = RowsPage(listOf(short) + Fake.shelves.drop(1))
        p.focus(p.tabs[3])
        org.junit.Assert.assertEquals("tabs", p.on)
        p.press(p.k.DirectionDown)
        org.junit.Assert.assertEquals("Continue Watching 0", p.on)
        p.fill(listOf(place("Continue Watching")) + Fake.shelves.drop(1))
        p.focus(p.tabs[3])
        p.press(p.k.DirectionDown)
        org.junit.Assert.assertEquals("on the loading row, not the one below it", "tabs", p.on)
        p.fill(Fake.shelves)
        org.junit.Assert.assertEquals("Continue Watching 0", p.on)
    }

    /** Only Real-Debrid linked and everything hidden as uncached: it says why, and OK shows them. */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun settingsSourcesCantTellCached() {
        ApplicationProvider.getApplicationContext<ValFlixApp>().graph.prefs.hideUncached = true
        val hidden = (1..4).map { i ->
            com.adamsbuilds.valflix.scrape.Source(hash = "h$i", name = "The.Long.Voyage.2026.1080p.WEB.h264-GRP$i", provider = "Add-on", sizeGb = 4.0 + i, seeders = 40, quality = "1080p",
                tags = listOf("AVC", "WEB"), cachedOn = emptySet(), directUrl = null)
        }
        val result = com.adamsbuilds.valflix.scrape.ScrapeResult(sources = emptyList(), totalFound = 4, linkedDebrids = listOf("RD"), hidden = hidden)
        val fr = FocusRequester()
        shot("sources_cant_tell_cached", fr) {
            Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 27.dp)) {
                com.adamsbuilds.valflix.ui.SourceList(result, emptyList(), false, fr, { _, _ -> }, {}, Modifier.fillMaxSize())
            }
        }
        compose.onNodeWithText("Show them").assertExists()
        compose.onRoot().performKeyInput { pressKey(androidx.compose.ui.input.key.Key.DirectionCenter) }
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(1200); compose.waitForIdle()
        saveWindow(compose, "sources_cant_tell_cached_shown")
        compose.onNodeWithText("Show them").assertDoesNotExist()
    }

    @Test
    fun home() {
        val fr = FocusRequester()
        shot("01_home", fr) {
            Box(Modifier.fillMaxSize()) {
                HomeLayout(Fake.shelves, Fake.shelves[1].items[0], HeroInfo(Fake.shelves[1].items[0], Fake.details(MediaType.MOVIE)), {}, {}, firstFocus = fr)
                TopTabs(0) {}
            }
        }
    }

    @Test
    fun homePosters() {
        ApplicationProvider.getApplicationContext<ValFlixApp>().graph.prefs.set("ui.posters", true)
        val fr = FocusRequester()
        shot("02_home_posters", fr) {
            Box(Modifier.fillMaxSize()) {
                HomeLayout(Fake.shelves, Fake.shelves[1].items[0], HeroInfo(Fake.shelves[1].items[0], Fake.details(MediaType.MOVIE)), {}, {}, firstFocus = fr)
                TopTabs(0) {}
            }
        }
    }

    @Test
    fun detailsMovie() {
        shot("03_details_movie") { DetailsContent(Fake.details(MediaType.MOVIE)) }
    }

    /**
     * Show page as on a real TV: a long overview pushes the cast fully below the screen, and going down to
     * More Like This scrolls the top of the page away. Every move must keep the focused thing on screen,
     * and Up from the cast must go to the episodes, then the season, then Play.
     */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
    @Test fun detailsNavigationLongPage() {
        val app = ApplicationProvider.getApplicationContext<ValFlixApp>()
        org.robolectric.Shadows.shadowOf(app.packageManager).setSystemFeature("android.software.leanback", true)
        val base = Fake.details(MediaType.TV)
        val long = base.copy(item = base.item.copy(overview = "Beginning in a time of relative peace, we follow an ensemble cast of characters as they confront the re-emergence of evil to Middle-earth. From the darkest depths of the Misty Mountains, to the majestic forests of Lindon, to the breathtaking island kingdom, to the furthest reaches of the map, these kingdoms and characters will carve out legacies that live on long after they are gone."))
        compose.setContent {
            ValFlixTheme(forceTv = true) {
                CompositionLocalProvider(LocalNav provides Nav(remember { mutableStateListOf<Screen>(Screen.Main) })) {
                    val input = LocalInputModeManager.current
                    LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                    DetailsContent(long, Fake.episodes)
                }
            }
        }
        val log = StringBuilder()
        fun settle() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(1200); compose.waitForIdle() }
        fun focused(): String = runCatching {
            val n = compose.onNode(androidx.compose.ui.test.isFocused())
            val b = n.fetchSemanticsNode().boundsInRoot
            val h = compose.onRoot().fetchSemanticsNode().size.height
            val where = if (b.top >= -1f && b.bottom <= h + 1f) "on screen" else "OFF SCREEN (${b.top.toInt()}..${b.bottom.toInt()} of $h)"
            n.printToString(4).lines().mapNotNull { l -> Regex("""(?:Text|ContentDescription) = '\[(.*?)\]'""").find(l)?.groupValues?.get(1) }.joinToString(" / ").take(60) + "   [" + where + "]"
        }.getOrElse { "none (${it.javaClass.simpleName})" }
        // Where the page sits: the "Season 1" button's top, or "-" when it's scrolled away.
        fun pageY(): String = runCatching {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Season 1"), useUnmergedTree = true).fetchSemanticsNodes()
                .firstOrNull()?.boundsInRoot?.top?.toInt()?.toString() ?: "-"
        }.getOrElse { "-" }
        fun press(key: androidx.compose.ui.input.key.Key, label: String) {
            runCatching { compose.onRoot().performKeyInput { pressKey(key) } }
            settle()
            log.append("$label -> ${focused()}   page at ${pageY()}\n")
        }
        fun snap(file: String) = compose.runOnIdle {
            val v = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(bmp))
            FileOutputStream(File(File("build/screens").apply { mkdirs() }, file)).use { bmp.compress(Bitmap.CompressFormat.PNG, 80, it) }
        }
        settle()
        log.append("start -> ${focused()}\n")
        val k = androidx.compose.ui.input.key.Key
        press(k.DirectionDown, "down (season)")
        press(k.DirectionDown, "down (episode)")
        press(k.DirectionRight, "right")
        press(k.DirectionDown, "down (cast, must be on screen)"); snap("nav_long_cast.png")
        press(k.DirectionDown, "down (More Like This)"); snap("nav_long_more.png")
        press(k.DirectionUp, "up (cast)")
        press(k.DirectionUp, "up (episode, not Play)"); snap("nav_long_back_to_episodes.png")
        press(k.DirectionUp, "up (season)")
        press(k.DirectionUp, "up (Play)")
        press(k.DirectionDown, "down (season)")
        press(k.DirectionDown, "down (episode)")
        press(k.DirectionDown, "down (cast)")
        press(k.DirectionUp, "up (episode)")
        // No bounce: between Play, seasons and episodes the page must not move at all.
        press(k.DirectionUp, "up (season) - page must not move")
        press(k.DirectionUp, "up (Play) - page must not move")
        press(k.DirectionDown, "down (season) - page must not move")
        press(k.DirectionDown, "down (episode) - page must not move")
        press(k.DirectionUp, "up (season) - page must not move")
        // From the very bottom back up: one glide to the first screen.
        press(k.DirectionDown, "down (episode)")
        press(k.DirectionDown, "down (cast)")
        press(k.DirectionDown, "down (More Like This)")
        press(k.DirectionUp, "up (cast)")
        press(k.DirectionUp, "up (episode) - page back where it opened")
        File("build/screens").apply { mkdirs() }.resolve("nav_details_long.txt").writeText(log.toString())
    }

    /** Movie in a collection: down to the bottom and back up, one press at a time, the focused card or button always on screen. */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
    @Test fun detailsCollectionNavigation() {
        val app = ApplicationProvider.getApplicationContext<ValFlixApp>()
        org.robolectric.Shadows.shadowOf(app.packageManager).setSystemFeature("android.software.leanback", true)
        val films = Fake.items(MediaType.MOVIE, 900).take(3)
        compose.setContent {
            ValFlixTheme(forceTv = true) {
                CompositionLocalProvider(LocalNav provides Nav(remember { mutableStateListOf<Screen>(Screen.Main) })) {
                    val input = LocalInputModeManager.current
                    LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                    DetailsContent(
                        Fake.details(MediaType.MOVIE),
                        initialCollection = com.adamsbuilds.valflix.tmdb.MovieCollection(77, "Voyage Collection", "", null, null, films),
                    )
                }
            }
        }
        val log = StringBuilder()
        val wrong = ArrayList<String>()
        fun settle() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(1500); compose.waitForIdle() }
        /** The top of what has focus, checking that all of it is on screen (null: nothing has it). */
        fun check(label: String): Int? {
            val h = compose.onRoot().fetchSemanticsNode().size.height
            val b = compose.onAllNodes(androidx.compose.ui.test.isFocused()).fetchSemanticsNodes().firstOrNull()
                ?.let { n -> n.positionInRoot.y to n.positionInRoot.y + n.size.height }
            val ok = b != null && b.first >= -1f && b.second <= h + 1f
            log.append("$label -> ${b?.let { "${it.first.toInt()}..${it.second.toInt()} of $h" } ?: "nothing focused"}${if (ok) "" else "   <-- WRONG"}\n")
            if (!ok) wrong += "$label: $b of $h"
            return b?.first?.toInt()
        }
        fun press(key: androidx.compose.ui.input.key.Key, label: String): Int? {
            compose.onRoot().performKeyInput { pressKey(key) }
            settle()
            return check(label)
        }
        settle()
        val k = androidx.compose.ui.input.key.Key
        val start = check("start")
        val down = listOf("cast", "collection button", "collection films", "More Like This", "More info").map { press(k.DirectionDown, "down ($it)") }
        val up = listOf("More Like This", "collection films", "collection button", "cast", "Play").map { press(k.DirectionUp, "up ($it)") }
        File("build/screens").apply { mkdirs() }.resolve("nav_collection.txt").writeText(log.toString())
        println("detailsCollectionNavigation\n$log")
        org.junit.Assert.assertTrue(wrong.joinToString("\n") + "\n" + log, wrong.isEmpty())
        // Up goes back through the same places, and ends where the page opened.
        org.junit.Assert.assertEquals(log.toString(), listOf(down[3], down[2]), listOf(up[0], up[1]))
        org.junit.Assert.assertEquals(log.toString(), start, up[4])
    }

    /** Show page: Up from an episode far along the row must land on the season, and Up again on Play. */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
    @Test fun detailsNavigation() {
        val app = ApplicationProvider.getApplicationContext<ValFlixApp>()
        org.robolectric.Shadows.shadowOf(app.packageManager).setSystemFeature("android.software.leanback", true)
        compose.setContent {
            ValFlixTheme(forceTv = true) {
                CompositionLocalProvider(LocalNav provides Nav(remember { mutableStateListOf<Screen>(Screen.Main) })) {
                    val input = LocalInputModeManager.current
                    LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                    DetailsContent(Fake.details(MediaType.TV), Fake.episodes)
                }
            }
        }
        val log = StringBuilder()
        fun settle() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(800); compose.waitForIdle() }
        fun focused(): String = runCatching {
            compose.onNode(androidx.compose.ui.test.isFocused()).printToString(4)
                .lines().mapNotNull { l -> Regex("""(?:Text|ContentDescription) = '\[(.*?)\]'""").find(l)?.groupValues?.get(1) }.joinToString(" / ").take(80)
        }.getOrElse { "none (${it.javaClass.simpleName})" }
        fun press(key: androidx.compose.ui.input.key.Key, label: String) {
            runCatching { compose.onRoot().performKeyInput { pressKey(key) } }
            settle()
            log.append("$label -> ${focused()}\n")
        }
        fun snap(file: String) = compose.runOnIdle {
            val v = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(bmp))
            FileOutputStream(File(File("build/screens").apply { mkdirs() }, file)).use { bmp.compress(Bitmap.CompressFormat.PNG, 80, it) }
        }
        settle()
        log.append("start -> ${focused()}\n")
        val k = androidx.compose.ui.input.key.Key
        press(k.DirectionDown, "down (season)")
        press(k.DirectionDown, "down (should be the up-to episode, E2)")
        repeat(2) { press(k.DirectionRight, "right") }
        press(k.DirectionDown, "down (cast)")
        snap("nav_details_cast.png")
        press(k.DirectionUp, "up (should be back on E4)")
        snap("nav_details_back_up.png")
        press(k.DirectionUp, "up (should be the season)")
        snap("nav_details_season.png")
        press(k.DirectionDown, "down (should be E4 again)")
        repeat(3) { press(k.DirectionRight, "right") }
        press(k.DirectionUp, "up from far right (should be the season)")
        press(k.DirectionUp, "up (should be Play/Resume)")
        press(k.DirectionDown, "down (season)")
        press(k.DirectionRight, "right (Season 2)")
        press(k.DirectionDown, "down (Season 2: first episode showing)")
        press(k.DirectionUp, "up (Season 2)")
        press(k.DirectionLeft, "left (Season 1)")
        press(k.DirectionDown, "down (Season 1: back on E7)")
        File("build/screens").apply { mkdirs() }.resolve("nav_details.txt").writeText(log.toString())
    }

    /** Library-style rows (ordinary focus search): Down from a card further along a row goes to the next row. */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
    @Test fun libraryNavigation() {
        val app = ApplicationProvider.getApplicationContext<ValFlixApp>()
        org.robolectric.Shadows.shadowOf(app.packageManager).setSystemFeature("android.software.leanback", true)
        fun many(offset: Int, n: Int) = (0 until n).map { i -> Fake.items(MediaType.MOVIE, offset).let { it[i % it.size].copy(id = 1000 + offset + i) } }
        val shelves = (0 until 6).map { r -> Shelf("Row $r", many(r * 100, 20)) }
        var focused = "none"
        val fr = FocusRequester()
        compose.setContent {
            ValFlixTheme(forceTv = true) {
                CompositionLocalProvider(LocalNav provides Nav(remember { mutableStateListOf<Screen>(Screen.Main) })) {
                    val input = LocalInputModeManager.current
                    LaunchedEffect(Unit) {
                        input.requestInputMode(InputMode.Keyboard)
                        kotlinx.coroutines.delay(300)
                        runCatching { fr.requestFocus() }
                    }
                    val rowSpec = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
                    CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides com.adamsbuilds.valflix.ui.steady(rowSpec)) {
                        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize()) {
                            items(shelves.size) { i ->
                                CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowSpec) {
                                    com.adamsbuilds.valflix.ui.ShelfRow(shelves[i].title, shelves[i].items, onClick = {}, onFocus = { focused = (it.id - 1000).toString() }, firstFocus = if (i == 0) fr else null)
                                }
                            }
                        }
                    }
                }
            }
        }
        val log = StringBuilder()
        fun settle() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(800); compose.waitForIdle() }
        fun press(key: androidx.compose.ui.input.key.Key, label: String, expect: String) {
            runCatching { compose.onRoot().performKeyInput { pressKey(key) } }
            settle()
            log.append("$label: $focused (expected $expect)${if (focused == expect) "" else "   <-- WRONG"}\n")
        }
        settle()
        val k = androidx.compose.ui.input.key.Key
        press(k.DirectionRight, "right", "1"); press(k.DirectionRight, "right", "2"); press(k.DirectionRight, "right", "3")
        press(k.DirectionDown, "down from 4th card", "100")
        press(k.DirectionRight, "right", "101")
        press(k.DirectionDown, "down from 2nd card", "200")
        press(k.DirectionDown, "down from 1st card", "300")
        press(k.DirectionUp, "up", "200")
        File("build/screens").apply { mkdirs() }.resolve("nav_library.txt").writeText(log.toString())
    }

    @Test
    fun detailsShow() {
        shot("04_details_show") { DetailsContent(Fake.details(MediaType.TV), Fake.episodes) }
    }

    @Test
    fun sources() {
        fun src(i: Int, q: String, gb: Double, on: Set<String>, name: String, tags: List<String>, direct: String? = null) =
            com.adamsbuilds.valflix.scrape.Source(
                hash = "h$i", name = name, provider = if (direct != null) "My server" else "Add-on",
                sizeGb = gb, seeders = 40 + i, quality = q, tags = tags, cachedOn = on, directUrl = direct,
            )
        val result = com.adamsbuilds.valflix.scrape.ScrapeResult(
            sources = listOf(
                src(1, "4K", 58.2, setOf("rd"), "The.Long.Voyage.2026.2160p.UHD.BluRay.REMUX.DV.HDR.HEVC.TrueHD.Atmos.7.1-GRP", listOf("DV", "HDR", "HEVC", "REMUX", "TRUEHD", "ATMOS")),
                src(2, "4K", 21.4, setOf("rd", "tb"), "The.Long.Voyage.2026.2160p.WEB-DL.DDP5.1.Atmos.DV.HDR.H.265-GRP", listOf("DV", "HDR", "HEVC", "WEB", "DD+", "ATMOS")),
                src(3, "1080p", 9.8, setOf("tb"), "The.Long.Voyage.2026.1080p.BluRay.x264.DTS-HD.MA.5.1-GRP", listOf("AVC", "BLURAY", "DTS-HD MA", "5.1")),
                src(4, "1080p", 4.1, emptySet(), "The.Long.Voyage.2026.1080p.WEB.h264-GRP", listOf("AVC", "WEB"), direct = "https://x"),
                src(5, "720p", 1.6, setOf("pm"), "The.Long.Voyage.2026.720p.WEBRip.x264.AAC-GRP", listOf("AVC", "WEB", "AAC")),
            ),
            totalFound = 87, linkedDebrids = listOf("RD", "TB", "PM"),
            debridNames = mapOf("rd" to "Real-Debrid", "pm" to "Premiumize", "tb" to "TorBox", "ad" to "AllDebrid", "oc" to "Offcloud"),
        )
        val fr = FocusRequester()
        shot("07_sources") {
            Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 27.dp)) {
                com.adamsbuilds.valflix.ui.SourceList(result, emptyList(), false, fr, { _, _ -> }, {}, Modifier.fillMaxSize())
            }
        }
    }

    @Test
    fun sourcesAnimeBadges() {
        fun src(i: Int, q: String, gb: Double, on: Set<String>, name: String, tags: List<String>, direct: String? = null) =
            com.adamsbuilds.valflix.scrape.Source(
                hash = "h$i", name = name, provider = if (direct != null) "My server" else "Add-on",
                sizeGb = gb, seeders = 40 + i, quality = q, tags = tags, cachedOn = on, directUrl = direct,
            )
        val result = com.adamsbuilds.valflix.scrape.ScrapeResult(
            sources = listOf(
                src(1, "4K", 58.2, setOf("rd"), "The.Long.Voyage.2026.2160p.UHD.BluRay.REMUX.DV.HDR.HEVC.TrueHD.Atmos.7.1-GRP", listOf("DV", "HDR", "HEVC", "REMUX", "TRUEHD", "ATMOS")),
                src(2, "4K", 21.4, setOf("rd", "tb"), "The.Long.Voyage.2026.2160p.WEB-DL.DDP5.1.Atmos.DV.HDR.H.265-GRP", listOf("DV", "HDR", "HEVC", "WEB", "DD+", "ATMOS")),
                src(3, "1080p", 9.8, setOf("tb"), "The.Long.Voyage.2026.1080p.BluRay.x264.DTS-HD.MA.5.1-GRP", listOf("AVC", "BLURAY", "DTS-HD MA", "5.1")),
                src(4, "1080p", 4.1, emptySet(), "The.Long.Voyage.2026.1080p.WEB.h264-GRP", listOf("AVC", "WEB"), direct = "https://x"),
                src(5, "720p", 1.6, setOf("pm"), "The.Long.Voyage.2026.720p.WEBRip.x264.AAC-GRP", listOf("AVC", "WEB", "AAC")),
            ),
            totalFound = 87, linkedDebrids = listOf("RD", "TB", "PM"),
            debridNames = mapOf("rd" to "Real-Debrid", "pm" to "Premiumize", "tb" to "TorBox", "ad" to "AllDebrid", "oc" to "Offcloud"),
        )
        val anime = result.copy(sources = result.sources.mapIndexed { i, s ->
            s.copy(name = when (i) { 0 -> "[Judas] Frieren - S01E12 [1080p][Dual-Audio]"; 2 -> "Frieren S01E12 1080p English Dub WEB-DL"; else -> s.name })
        })
        shot("07b_sources_anime_badges") {
            Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 27.dp)) {
                com.adamsbuilds.valflix.ui.SourceList(anime, emptyList(), false, FocusRequester(), { _, _ -> }, {}, Modifier.fillMaxSize(), showAudioKind = true)
            }
        }
    }

    @Test
    fun noDebrid() {
        val result = com.adamsbuilds.valflix.scrape.ScrapeResult(emptyList(), 87, emptyList(), noDebrid = true)
        shot("08_sources_no_debrid") {
            Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 27.dp)) {
                com.adamsbuilds.valflix.ui.SourceList(result, emptyList(), false, FocusRequester(), { _, _ -> }, {}, Modifier.fillMaxSize())
            }
        }
    }

    // Every page of Settings, tall enough to show it all.
    private fun page(i: Int, name: String) = shot("05_settings_$name") {
        Box(Modifier.fillMaxSize()) { SettingsTab(start = i); TopTabs(6) {} }
    }
    @Config(sdk = [34], qualifiers = "w960dp-h1500dp-xhdpi") @Test fun settingsAccounts() = page(0, "accounts")
    @Config(sdk = [34], qualifiers = "w960dp-h1500dp-xhdpi") @Test fun settingsSources() = page(4, "sources")
    @Config(sdk = [34], qualifiers = "w960dp-h1500dp-xhdpi") @Test fun settingsServers() = page(3, "servers")
    @Config(sdk = [34], qualifiers = "w960dp-h1500dp-xhdpi") @Test fun settingsPlayback() = page(5, "playback")
    @Config(sdk = [34], qualifiers = "w960dp-h1500dp-xhdpi") @Test fun settingsTvSound() = page(6, "tv_sound")
    @Config(sdk = [34], qualifiers = "w960dp-h1500dp-xhdpi") @Test fun settingsAppearance() = page(7, "appearance")
    @Test fun settingsAbout() = page(8, "about")

    @Test fun clockOnTabs() = shot("05_clock") {
        Box(Modifier.fillMaxSize()) { SettingsTab(start = 1); TopTabs(6) {}; TabClock() }
    }
    @Test fun clockInPlayer() = osdShot("osd_16_clock") { it.visible = true; it.clock = true }
    @Test fun osdStillWatchingAlone() = osdShot("osd_17_still_watching_alone") { it.stillWatching = nextEp; it.nextCard = nextEp }

    @Test
    fun settings() {
        shot("05_settings") {
            Box(Modifier.fillMaxSize()) {
                SettingsTab()
                TopTabs(6) {}
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class PhoneScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun phoneHome() {
        val ctx = ApplicationProvider.getApplicationContext<ValFlixApp>()
        Coil.setImageLoader(ImageLoader.Builder(ctx).components { add(FakeImages()) }.build())
        ctx.graph.prefs.set("ui.posters", false)
        compose.setContent {
            ValFlixTheme(forceTv = false) {
                CompositionLocalProvider(LocalNav provides Nav(remember { mutableStateListOf<Screen>(Screen.Main) })) {
                    Box(Modifier.fillMaxSize()) {
                        HomeLayout(Fake.shelves, Fake.shelves[1].items[0], HeroInfo(Fake.shelves[1].items[0], Fake.details(MediaType.MOVIE)), {}, {})
                        TopTabs(0) {}
                    }
                }
            }
        }
        saveWindow(compose, "06_phone_home")
    }

    /** Drives the rows with D-pad presses and writes where focus (and the scroll) lands to build/screens/nav*.txt. */
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi") @Test fun navigation() = navRun("nav_landscape", posters = false, restore = false)
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi") @Test fun navigationPosters() = navRun("nav_posters", posters = true, restore = false)
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi") @Test fun navigationRestore() = navRun("nav_restore", posters = true, restore = true)

    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi") @Test fun navigationLikeHome() = navHome("nav_home_small_posters", posters = true, size = 0)
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi") @Test fun navigationLikeHomeMedium() = navHome("nav_home_medium_posters", posters = true, size = 1)
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi") @Test fun navigationLikeHomeLarge() = navHome("nav_home_large_posters", posters = true, size = 2)
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi") @Test fun navigationLikeHomeMediumLandscape() = navHome("nav_home_medium_landscape", posters = false, size = 1)
    // Back from a title opened from a row's first card: moving along that row and then Down must go down.
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi") @Test fun navigationLikeHomeAfterReturn() = navHome("nav_home_after_return", posters = false, size = 1, restore = true)

    /** Like the real Home: hero follows focus, mixed landscape/poster rows of different lengths. */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    private fun navHome(name: String, posters: Boolean, size: Int, restore: Boolean = false) {
        val app = ApplicationProvider.getApplicationContext<ValFlixApp>()
        app.graph.prefs.set("ui.posters", posters)
        app.graph.prefs.set("ui.card_big", if (posters) size >= 1 else size >= 2)
        org.robolectric.Shadows.shadowOf(app.packageManager).setSystemFeature("android.software.leanback", true)
        fun many(offset: Int, n: Int) = (0 until n).map { i -> Fake.items(MediaType.MOVIE, offset).let { it[i % it.size].copy(id = 1000 + offset + i) } }
        val shelves = listOf(
            Shelf("Continue Watching", many(0, 8).map { it.copy(subtitle = "S1 E2", progress = 0.4f) }, landscape = true),
            Shelf("Trending This Week", many(100, 30)),
            Shelf("Next Episode", many(200, 10).map { it.copy(subtitle = "S2 E1") }, landscape = true),
            Shelf("Watchlist · Movies", many(300, 5)),
            Shelf("Watchlist · Shows", many(400, 1)),
            Shelf("Popular Movies", many(500, 30)),
            Shelf("Popular Shows", many(600, 30)),
        )
        var focused = "none"
        val fr = FocusRequester()
        lateinit var list: androidx.compose.foundation.lazy.LazyListState
        compose.setContent {
            ValFlixTheme(forceTv = true) {
                CompositionLocalProvider(LocalNav provides Nav(remember { mutableStateListOf<Screen>(Screen.Main) })) {
                    val input = LocalInputModeManager.current
                    list = androidx.compose.foundation.lazy.rememberLazyListState()
                    val heroState = remember { androidx.compose.runtime.mutableStateOf(shelves[0].items[0]) }
                    val restored = remember { androidx.compose.runtime.mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        input.requestInputMode(InputMode.Keyboard)
                        kotlinx.coroutines.delay(300)
                        if (!restore) runCatching { fr.requestFocus() }
                    }
                    Box(Modifier.fillMaxSize()) {
                        HomeLayout(
                            shelves, heroState.value, heroState.value?.let { HeroInfo(it, null) },
                            onFocus = { heroState.value = it; focused = (it.id - 1000).toString() }, onClick = {},
                            firstFocus = fr, listState = list,
                            restoreKey = if (restore && !restored.value) "movie:1000" else null,
                            restoreRow = if (restore) "Continue Watching" else null,
                            onRestored = { restored.value = true },
                        )
                        TopTabs(0) {}
                    }
                }
            }
        }
        val log = StringBuilder()
        fun settle() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(800); compose.waitForIdle() }
        fun where() = "row ${list.firstVisibleItemIndex} +${list.firstVisibleItemScrollOffset}px"
        settle()
        log.append("start: $focused   [${where()}]\n")
        fun press(key: androidx.compose.ui.input.key.Key, label: String, expect: String) {
            val r = runCatching { compose.onRoot().performKeyInput { pressKey(key) }; settle() }
            log.append("$label: $focused (expected $expect)${if (focused == expect) "" else "   <-- WRONG"}   [${where()}]${r.exceptionOrNull()?.let { "  ERROR " + it } ?: ""}\n")
        }
        val down = androidx.compose.ui.input.key.Key.DirectionDown
        val up = androidx.compose.ui.input.key.Key.DirectionUp
        var shotNo = 0
        fun snap() {
            if (size != 1 || !posters) return
            compose.runOnIdle {
                val v = compose.activity.window.decorView
                val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
                v.draw(Canvas(bmp))
                val dir = File("build/screens").apply { mkdirs() }
                FileOutputStream(File(dir, "nav_medium_%02d.png".format(shotNo++))).use { bmp.compress(Bitmap.CompressFormat.PNG, 80, it) }
            }
        }
        if (restore) {
            val right = androidx.compose.ui.input.key.Key.DirectionRight
            listOf("1", "2", "3", "4", "5", "6").forEach { press(right, "right", it) }
            press(down, "down from 7th card", "100")
            press(up, "up", "0")
            listOf("1", "2", "3", "4", "5").forEach { press(right, "right", it) }
            press(down, "down from 6th card", "100")
            File("build/screens").apply { mkdirs() }.resolve("$name.txt").writeText(log.toString())
            return
        }
        snap()
        listOf("100", "200", "300", "400", "500", "600").forEach { press(down, "down", it); snap() }
        listOf("500", "400", "300", "200", "100", "0").forEach { press(up, "up", it); snap() }
        // From a card further along a row, Down should still go to the next row (its first card).
        val right = androidx.compose.ui.input.key.Key.DirectionRight
        press(right, "right", "1"); press(right, "right", "2"); press(right, "right", "3")
        press(down, "down from 4th card", "100")
        press(right, "right", "101"); press(right, "right", "102")
        press(down, "down from 3rd card", "200")
        press(right, "right", "201")
        press(up, "up from 2nd card", "100")
        File("build/screens").apply { mkdirs() }.resolve("$name.txt").writeText(log.toString())
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    private fun navRun(name: String, posters: Boolean, restore: Boolean) {
        val app = ApplicationProvider.getApplicationContext<ValFlixApp>()
        app.graph.prefs.set("ui.posters", posters)
        org.robolectric.Shadows.shadowOf(app.packageManager).setSystemFeature("android.software.leanback", true)
        val shelves = listOf(
            Shelf("A", Fake.items(MediaType.MOVIE, 0)),
            Shelf("B", Fake.items(MediaType.MOVIE, 20)),
            Shelf("Short", Fake.items(MediaType.MOVIE, 40).take(1)),
            Shelf("D", Fake.items(MediaType.MOVIE, 60)),
            Shelf("E", Fake.items(MediaType.MOVIE, 80)),
            Shelf("F", Fake.items(MediaType.MOVIE, 100)),
        )
        var focused = "none"
        val fr = FocusRequester()
        lateinit var list: androidx.compose.foundation.lazy.LazyListState
        compose.setContent {
            ValFlixTheme(forceTv = true) {
                CompositionLocalProvider(LocalNav provides Nav(remember { mutableStateListOf<Screen>(Screen.Main) })) {
                    val input = LocalInputModeManager.current
                    list = androidx.compose.foundation.lazy.rememberLazyListState()
                    LaunchedEffect(Unit) {
                        input.requestInputMode(InputMode.Keyboard)
                        kotlinx.coroutines.delay(300)
                        if (!restore) runCatching { fr.requestFocus() }
                    }
                    Box(Modifier.fillMaxSize()) {
                        HomeLayout(
                            shelves, shelves[0].items[0], null,
                            onFocus = { focused = (it.id - 1000).toString() }, onClick = {},
                            firstFocus = fr, listState = list,
                            restoreKey = if (restore) "movie:1020" else null, restoreRow = if (restore) "B" else null,
                        )
                        TopTabs(0) {}
                    }
                }
            }
        }
        val log = StringBuilder()
        fun settle() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(800); compose.waitForIdle() }
        fun where() = "row ${list.firstVisibleItemIndex} +${list.firstVisibleItemScrollOffset}px"
        settle()
        log.append("start: $focused   [${where()}]\n")
        fun press(key: androidx.compose.ui.input.key.Key, label: String, expect: String) {
            val r = runCatching {
                compose.onRoot().performKeyInput { pressKey(key) }
                settle()
            }
            log.append("$label: $focused (expected $expect)${if (focused == expect) "" else "   <-- WRONG"}   [${where()}]${r.exceptionOrNull()?.let { "  ERROR " + it } ?: ""}\n")
        }
        val down = androidx.compose.ui.input.key.Key.DirectionDown
        val up = androidx.compose.ui.input.key.Key.DirectionUp
        val right = androidx.compose.ui.input.key.Key.DirectionRight
        val left = androidx.compose.ui.input.key.Key.DirectionLeft
        if (restore) {
            press(down, "down from B first card (restored)", "40")
            press(up, "up from Short", "20")
            press(up, "up from B first card", "0")
            press(down, "down from A first card", "20")
            press(down, "down again", "40")
        } else {
            press(down, "down from A first card", "20")
            press(down, "down from B first card", "40")
            press(down, "down from Short", "60")
            press(right, "right", "61")
            press(down, "down from D second card", "80")
            press(down, "down from E first card", "100")
            press(up, "up from F first card", "80")
            press(up, "up from E first card", "60")
            press(up, "up from D first card", "40")
            press(up, "up from Short", "20")
            press(right, "right", "21")
            press(left, "left", "20")
            press(down, "down from B first card again", "40")
            press(up, "up", "20")
            press(up, "up from B first card", "0")
            // Two quick presses with no settling in between.
            runCatching {
                compose.onRoot().performKeyInput { pressKey(down); pressKey(down) }
                settle()
            }
            log.append("two quick downs from A first card: $focused (expected 40)   [${where()}]\n")
        }
        File("build/screens").apply { mkdirs() }.resolve("$name.txt").writeText(log.toString())
        println(log)
    }

    @Test
    fun liveSegments() {
        val out = StringBuilder()
        val raw = listOf(
            "https://api.theintrodb.org/v4/media?tmdb_id=1396&season=1&episode=1",
            "https://api.introdb.app/intro?imdb_id=tt0944947&season=1&episode=1",
            "https://api.introdb.app/intro?imdb_id=tt0903747&season=2&episode=1",
            "https://api.jikan.moe/v4/anime?q=Frieren&limit=2&sfw=true",
            "https://arm.haglund.dev/api/v2/ids?source=imdb&id=tt22248376",
            "https://arm.haglund.dev/api/v2/themoviedb?id=209867",
        )
        raw.forEach { u ->
            val r = kotlinx.coroutines.runBlocking { runCatching { com.adamsbuilds.valflix.core.Http.get(u) }.getOrNull() }
            out.append("== $u\n   ${r?.code} ${r?.body?.take(700)}\n")
        }
        listOf("ValFlix/1.0", "okhttp/4.12.0").forEach { ua ->
            val u = "https://api.theintrodb.org/v4/media?tmdb_id=1396&season=1&episode=1"
            val r = kotlinx.coroutines.runBlocking { runCatching { com.adamsbuilds.valflix.core.Http.get(u, mapOf("User-Agent" to ua)) }.getOrNull() }
            out.append("== [$ua] $u\n   ${r?.code} ${r?.body?.take(500)}\n")
        }
        val cases = listOf(
            arrayOf(1396, "tt0903747", false, 1, 1, 2_820_000L, null),
            arrayOf(1399, "tt0944947", false, 1, 1, 3_720_000L, null),
            arrayOf(209867, "tt22248376", false, 1, 5, 1_440_000L, "Sousou no Frieren"),
            arrayOf(157336, "tt0816692", true, null, null, 10_140_000L, null),
        )
        cases.forEach { c ->
            val seg = kotlinx.coroutines.runBlocking {
                runCatching {
                    com.adamsbuilds.valflix.player.SegmentDb.fetch(c[0] as Int, c[1] as String, c[2] as Boolean, c[3] as Int?, c[4] as Int?, c[5] as Long, c[6] as String?)
                }.getOrElse { out.append("ERROR $it\n"); null }
            }
            out.append("## ${c[1]} S${c[3]}E${c[4]}: $seg\n")
        }
        File("build/screens").apply { mkdirs() }.resolve("live_segments.txt").writeText(out.toString())
    }
}

