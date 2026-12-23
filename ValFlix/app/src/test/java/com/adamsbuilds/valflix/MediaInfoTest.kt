package com.adamsbuilds.valflix

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.adamsbuilds.valflix.player.ChunkedDataSource
import com.adamsbuilds.valflix.player.ConnectPolicy
import com.adamsbuilds.valflix.player.MediaInfo
import com.adamsbuilds.valflix.player.Trailers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MediaInfoTest {
    private fun video(mime: String, codecs: String?, transfer: Int = C.COLOR_TRANSFER_SDR) = Format.Builder()
        .setSampleMimeType(mime).setCodecs(codecs)
        .setColorInfo(ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorTransfer(transfer).setColorRange(C.COLOR_RANGE_LIMITED).build())
        .build()

    @Test fun oldFormatsGoToTheBackupPlayer() {
        val c = com.adamsbuilds.valflix.player.Codecs
        assertEquals(true, c.isOldFile("Some.Film.1972.DVDRip.XviD.avi"))
        assertEquals(true, c.isOldFile("https://x.example/dl/Film.WMV?token=a.mkv"))
        assertEquals(false, c.isOldFile("Show.S01E01.1080p.WEB-DL.mkv"))
        assertEquals(false, c.isOldFile("The.Avi.Story.2020.1080p"))
        assertEquals(true, c.isOldVideo(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_MP4V).build()))
        assertEquals(false, c.isOldVideo(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build()))
        assertEquals(false, c.isOldVideo(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build()))
    }

    @Test fun videoCodecs() {
        assertEquals("HEVC Main 10 @ L5.1", MediaInfo.videoCodec(video(MimeTypes.VIDEO_H265, "hvc1.2.4.L153.B0")))
        assertEquals("HEVC Main 10 @ L5.1 High tier", MediaInfo.videoCodec(video(MimeTypes.VIDEO_H265, "hev1.2.4.H153.90")))
        assertEquals("H.264 High @ L4.0", MediaInfo.videoCodec(video(MimeTypes.VIDEO_H264, "avc1.640028")))
        assertEquals("AV1 Main @ L5.0", MediaInfo.videoCodec(video(MimeTypes.VIDEO_AV1, "av01.0.12M.10")))
        assertEquals("Dolby Vision profile 8, level 6 (HEVC)", MediaInfo.videoCodec(video(MimeTypes.VIDEO_DOLBY_VISION, "dvhe.08.06")))
        assertEquals("HEVC", MediaInfo.videoCodec(video(MimeTypes.VIDEO_H265, null)))
        assertEquals(10, MediaInfo.bitDepth(video(MimeTypes.VIDEO_H265, "hvc1.2.4.L153.B0")))
    }

    @Test fun dynamicRange() {
        assertEquals("HDR10 (PQ)", MediaInfo.dynamicRange(video(MimeTypes.VIDEO_H265, "hvc1.2.4.L153.B0", C.COLOR_TRANSFER_ST2084)))
        assertEquals("Dolby Vision with HDR10 (PQ) base", MediaInfo.dynamicRange(video(MimeTypes.VIDEO_DOLBY_VISION, "dvhe.08.06", C.COLOR_TRANSFER_ST2084)))
        assertEquals("HLG", MediaInfo.dynamicRange(video(MimeTypes.VIDEO_H265, null, C.COLOR_TRANSFER_HLG)))
        assertEquals("BT.2020 · PQ · limited range", MediaInfo.colour(video(MimeTypes.VIDEO_H265, null, C.COLOR_TRANSFER_ST2084)))
    }

    @Test fun audio() {
        assertEquals("Dolby Digital Plus with Atmos (E-AC3 JOC)", MediaInfo.audioCodec(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).build()))
        assertEquals("AAC LC", MediaInfo.audioCodec(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setCodecs("mp4a.40.2").build()))
        assertEquals("5.1", MediaInfo.channels(6))
        assertEquals("7.1", MediaInfo.channels(8))
        assertEquals("ffmpegLavc60.3.100-truehd (software)", MediaInfo.decoder("ffmpegLavc60.3.100-truehd"))
        assertEquals("OMX.amlogic.hevc.decoder.awesome2 (hardware)", MediaInfo.decoder("OMX.amlogic.hevc.decoder.awesome2"))
    }

    /** Runs [frames] frames of [inCh]-channel audio through Sound in [mode]; returns the output samples (-1..1). */
    private fun process(mode: com.adamsbuilds.valflix.player.SoundMode, inCh: Int, frames: Int, sample: (frame: Int, ch: Int) -> Float): FloatArray {
        com.adamsbuilds.valflix.player.Sound.mode = mode
        val p = com.adamsbuilds.valflix.player.SoundProcessor()
        val out = p.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48000, inCh, C.ENCODING_PCM_16BIT))
        p.flush()
        val buf = java.nio.ByteBuffer.allocateDirect(frames * inCh * 2).order(java.nio.ByteOrder.nativeOrder())
        for (f in 0 until frames) for (c in 0 until inCh) buf.putShort((sample(f, c).coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        buf.flip()
        p.queueInput(buf)
        val o = p.output
        val res = FloatArray(o.remaining() / 2) { o.getShort() / 32768f }
        com.adamsbuilds.valflix.player.Sound.mode = com.adamsbuilds.valflix.player.SoundMode.ORIGINAL
        assertEquals(if (inCh == 1) 1 else 2, out.channelCount)
        return res
    }

    private fun rms(a: FloatArray, from: Int, to: Int) = kotlin.math.sqrt((from until to).sumOf { (a[it] * a[it]).toDouble() } / (to - from))

    @Test fun originalLeavesAudioAlone() {
        com.adamsbuilds.valflix.player.Sound.mode = com.adamsbuilds.valflix.player.SoundMode.ORIGINAL
        val p = com.adamsbuilds.valflix.player.SoundProcessor()
        p.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48000, 6, C.ENCODING_PCM_16BIT))
        assertEquals(false, p.isActive)
    }

    @Test fun dialogueBoostRaisesTheCentreChannel() {
        val sr = 48000
        // 5.1: dialogue only in the centre, effects only in the surrounds, same level.
        val voice = process(com.adamsbuilds.valflix.player.SoundMode.DIALOGUE, 6, sr) { f, c -> if (c == 2) 0.1f * kotlin.math.sin(f * 0.05f) else 0f }
        val fx = process(com.adamsbuilds.valflix.player.SoundMode.DIALOGUE, 6, sr) { f, c -> if (c == 4 || c == 5) 0.1f * kotlin.math.sin(f * 0.05f) else 0f }
        assertEquals(sr * 2, voice.size)
        val v = rms(voice, sr, sr * 2); val e = rms(fx, sr, sr * 2)
        org.junit.Assert.assertTrue("voice $v vs effects $e", v > e * 1.5)
    }

    @Test fun nightModeEvensOutLoudAndQuietAndNeverClips() {
        val sr = 48000
        // Stereo: 1 s quiet (-40 dB) then 1 s loud (-3 dB).
        val o = process(com.adamsbuilds.valflix.player.SoundMode.NIGHT, 2, sr * 2) { f, _ -> (if (f < sr) 0.01f else 0.7f) * kotlin.math.sin(f * 0.07f) }
        val quiet = rms(o, sr / 2 * 2, sr * 2)          // second half of the quiet second
        val loud = rms(o, sr * 3, sr * 4)               // second half of the loud second
        val inRatio = 0.7 / 0.01
        org.junit.Assert.assertTrue("loud/quiet ${loud / quiet} should be far below $inRatio", loud / quiet < inRatio / 4)
        org.junit.Assert.assertTrue("quiet part got louder: $quiet", quiet > 0.01 / kotlin.math.sqrt(2.0))
        org.junit.Assert.assertTrue("peak ${o.maxOf { kotlin.math.abs(it) }}", o.maxOf { kotlin.math.abs(it) } <= 0.9f)
    }

    @Test fun plexioStreamsReadRight() {
        val raw = org.json.JSONObject()
            .put("name", "Home Movies")
            .put("description", "The Florist (2026).mkv\nTranscode 720p\n🇺🇸 (🇺🇸)")
            .put("url", "http://192.168.1.20:32400/video/:/transcode/universal/start.m3u8?X-Plex-Token=x")
            .put("subtitles", org.json.JSONArray().put(org.json.JSONObject().put("id", "1").put("lang", "English (SRT External)").put("url", "http://192.168.1.20:32400/library/streams/9")))
        val h = com.adamsbuilds.valflix.scrape.Scrapers.parseStremioStream(raw)!!
        assertEquals("The Florist (2026).mkv", h.name)
        assertEquals("720p", h.qualityHint)
        assertEquals("Transcode 720p", h.variant)
        assertEquals(1, h.subtitles.size)
        assertEquals("4K", com.adamsbuilds.valflix.scrape.Scrapers.resolution("Direct Play 4k"))
        assertEquals("1080p", com.adamsbuilds.valflix.scrape.Scrapers.resolution("Direct Play 1080"))
        assertEquals("SD", com.adamsbuilds.valflix.scrape.Scrapers.resolution("Direct Play sd"))
    }

    @Test fun dolbyVisionFallsBackOnlyWhereItCantWork() {
        fun dv(c: String) = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs(c).build()
        val dvm = com.adamsbuilds.valflix.player.DolbyVision
        assertEquals(7, dvm.profile(dv("dvhe.07.06")))
        assertEquals(8, dvm.profile(dv("dvhe.08.06")))
        dvm.mode = "auto"
        // No Dolby Vision decoder in the test device: 7 and 8 play their HDR10 picture, 5 can't.
        assertEquals(MimeTypes.VIDEO_H265, dvm.baseLayer(dv("dvhe.07.06"))?.sampleMimeType)
        assertEquals(MimeTypes.VIDEO_H265, dvm.baseLayer(dv("dvhe.08.06"))?.sampleMimeType)
        assertEquals(null, dvm.baseLayer(dv("dvhe.05.06")))
        assertEquals(null, dvm.baseLayer(video(MimeTypes.VIDEO_H265, "hvc1.2.4.L153.B0")))
        dvm.converted = null
    }

    /** A pretend server: answers byte ranges of [data], and can fail once partway or refuse a link. */
    private class FakeHttp(val data: ByteArray, val failAt: Long = -1, val refuseUri: String? = null) : HttpDataSource {
        val requests = mutableListOf<String>()
        private var uri: Uri? = null
        private var pos = 0L
        private var stop = 0L
        private var failed = false
        private var headers: Map<String, List<String>> = emptyMap()
        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            requests += "${dataSpec.uri.lastPathSegment}:${dataSpec.position}+${dataSpec.length}"
            if (dataSpec.uri.toString() == refuseUri) throw HttpDataSource.InvalidResponseCodeException(403, "Forbidden", null, emptyMap(), dataSpec, ByteArray(0))
            pos = dataSpec.position
            stop = if (dataSpec.length == C.LENGTH_UNSET.toLong()) data.size.toLong() else minOf(data.size.toLong(), pos + dataSpec.length)
            headers = mapOf("Content-Range" to listOf("bytes $pos-${stop - 1}/${data.size}"))
            return stop - pos
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= stop) return C.RESULT_END_OF_INPUT
            if (!failed && failAt in pos until pos + length) { failed = true; throw IOException("connection reset") }
            val n = minOf(length.toLong(), stop - pos).toInt()
            System.arraycopy(data, pos.toInt(), buffer, offset, n)
            pos += n
            return n
        }
        override fun close() {}
        override fun getUri(): Uri? = uri
        override fun getResponseHeaders(): Map<String, List<String>> = headers
        override fun getResponseCode(): Int = 206
        override fun setRequestProperty(name: String, value: String) {}
        override fun clearRequestProperty(name: String) {}
        override fun clearAllRequestProperties() {}
        override fun addTransferListener(transferListener: TransferListener) {}
    }

    private fun readAll(source: ChunkedDataSource, spec: DataSpec): ByteArray {
        val out = ByteArrayOutputStream()
        source.open(spec)
        val buf = ByteArray(1000)
        while (true) {
            val n = source.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        source.close()
        return out.toByteArray()
    }

    @Test fun readsTheWholeFileInPieces() {
        val data = ByteArray(25_000) { (it * 31 % 251).toByte() }
        val http = FakeHttp(data)
        val got = readAll(ChunkedDataSource(http, "video", pieceBytes = 10_000), DataSpec(Uri.parse("https://x.googlevideo.com/v")))
        assertArrayEquals(data, got)
        assertEquals(listOf("v:0+10000", "v:10000+10000", "v:20000+5000"), http.requests)
    }

    @Test fun carriesOnAfterABreakFromTheSameSpot() {
        val data = ByteArray(25_000) { (it * 7 % 253).toByte() }
        val http = FakeHttp(data, failAt = 13_500)
        val got = readAll(ChunkedDataSource(http, "video", pieceBytes = 10_000), DataSpec.Builder().setUri("https://x.googlevideo.com/v").setPosition(2_000).build())
        assertArrayEquals(data.copyOfRange(2_000, data.size), got)
    }

    @Test fun refusedLinkGetsAFreshOne() {
        val data = ByteArray(12_000) { it.toByte() }
        val http = FakeHttp(data, refuseUri = "https://x.googlevideo.com/old")
        val got = readAll(ChunkedDataSource(http, "audio", pieceBytes = 5_000, refresh = { "https://x.googlevideo.com/new" }), DataSpec(Uri.parse("https://x.googlevideo.com/old")))
        assertArrayEquals(data, got)
        assertEquals("new", http.requests.last().substringBefore(':'))
    }

    /** Real YouTube: resolve a trailer and read 12 MB of it in pieces (reports, doesn't fail if YouTube blocks CI). */
    @Test fun liveTrailerInPieces() {
        val out = StringBuilder()
        runCatching {
            val stream = runBlocking { Trailers.resolve("YoHD9XEInc0", 1080) }
            out.appendLine("resolved: ${stream != null} ${Trailers.lastError ?: ""}")
            if (stream != null) {
                val up = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(com.adamsbuilds.valflix.core.Http.client)
                    .setUserAgent("Mozilla/5.0 (Windows NT 10.0; rv:128.0) Gecko/20100101 Firefox/128.0")
                val src = ChunkedDataSource(up.createDataSource(), "video")
                val t0 = System.currentTimeMillis()
                val len = src.open(DataSpec(Uri.parse(stream.videoUrl)))
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (total < 12L * 1024 * 1024) {
                    val n = src.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    total += n
                }
                src.close()
                val s = (System.currentTimeMillis() - t0) / 1000.0
                out.appendLine("file ${len / 1048576} MB, read ${total / 1048576} MB in ${"%.1f".format(s)} s")
            }
        }.onFailure { out.appendLine("failed: ${it.javaClass.simpleName} ${it.message}") }
        File("build/screens").apply { mkdirs() }.resolve("trailer_live.txt").writeText(out.toString())
    }

    private fun loadError(e: IOException, count: Int) = androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
        androidx.media3.exoplayer.source.LoadEventInfo(1L, DataSpec(Uri.parse("https://cdn.example/f.mkv")), 0L),
        androidx.media3.exoplayer.source.MediaLoadData(C.DATA_TYPE_MEDIA),
        e, count,
    )

    private fun wrapped(cause: Throwable) = HttpDataSource.HttpDataSourceException(
        IOException(java.util.concurrent.ExecutionException(cause)), DataSpec(Uri.parse("https://cdn.example/f.mkv")),
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, HttpDataSource.HttpDataSourceException.TYPE_OPEN,
    )

    @Test fun serverThatNeverAnswersStopsAfterTwoTries() {
        val policy = ConnectPolicy()
        val noAnswer = wrapped(java.net.SocketTimeoutException("failed to connect to stream-na.energycdn.com/195.181.171.144 (port 443) after 15000ms"))
        assertEquals(true, ConnectPolicy.isConnectFailure(noAnswer))
        assertEquals(1_000L, policy.getRetryDelayMsFor(loadError(noAnswer, 1)))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(loadError(noAnswer, 2)))
    }

    @Test fun slowOrDroppedDownloadsKeepTheUsualRetries() {
        val policy = ConnectPolicy()
        val readTimeout = wrapped(java.net.SocketTimeoutException("timeout"))
        assertEquals(false, ConnectPolicy.isConnectFailure(readTimeout))
        assertEquals(false, policy.getRetryDelayMsFor(loadError(readTimeout, 2)) == C.TIME_UNSET)
        assertEquals(false, policy.getRetryDelayMsFor(loadError(readTimeout, 3)) == C.TIME_UNSET)
        // A quick refusal counts as unreachable for recovering, but keeps the player's own retries.
        val refused = wrapped(java.net.ConnectException("Connection refused"))
        assertEquals(true, ConnectPolicy.isConnectFailure(refused))
        assertEquals(false, policy.getRetryDelayMsFor(loadError(refused, 2)) == C.TIME_UNSET)
    }
}
