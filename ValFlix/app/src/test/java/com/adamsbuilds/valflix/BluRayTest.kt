package com.adamsbuilds.valflix

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.TsPayloadReader
import com.adamsbuilds.valflix.player.BluRay
import com.adamsbuilds.valflix.player.DiscLanguages
import com.adamsbuilds.valflix.player.MkvCounts
import com.adamsbuilds.valflix.player.SafeSubtitleParserFactory
import com.adamsbuilds.valflix.player.TrackNames
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream

/** Full Blu-ray disc files in the normal player, their languages, and telling subtitle tracks apart. */
@RunWith(RobolectricTestRunner::class)
class BluRayTest {
    /** Three seconds made with ffmpeg the way discs are written: H.264, Dolby Digital and DTS. */
    private val disc: ByteArray by lazy { javaClass.classLoader!!.getResourceAsStream("disc.m2ts")!!.readBytes() }
    private val plain: ByteArray by lazy { ByteArrayOutputStream().also { o -> for (i in disc.indices step 192) o.write(disc, i + 4, 188) }.toByteArray() }
    private fun source(data: ByteArray) = BluRay.Factory(DataSource.Factory { ByteArrayDataSource(data) }).createDataSource()

    private fun read(s: DataSource, from: Long, length: Long = C.LENGTH_UNSET.toLong(), piece: Int = 1000): Pair<Long, ByteArray> {
        val said = s.open(DataSpec.Builder().setUri(Uri.parse("https://example.com/00042.m2ts")).setPosition(from).setLength(length).build())
        val out = ByteArrayOutputStream(); val buf = ByteArray(piece)
        while (true) { val n = s.read(buf, 0, buf.size); if (n < 0) break; out.write(buf, 0, n) }
        s.close()
        return said to out.toByteArray()
    }

    @Test fun takesOutTheExtraBytes() {
        val s = source(disc)
        for (piece in listOf(1, 3, 191, 1000, 65536)) assertArrayEquals("reading $piece at a time", plain, read(s, 0, piece = piece).second)
        for (from in listOf(1L, 187L, 188L, 189L, 5000L, plain.size - 1L)) {
            val (said, got) = read(s, from)
            assertEquals("length from $from", plain.size - from, said)
            assertArrayEquals("from $from", plain.copyOfRange(from.toInt(), plain.size), got)
        }
        val (said, part) = read(s, 200, 1000)
        assertEquals(1000L, said); assertArrayEquals(plain.copyOfRange(200, 1200), part)
    }

    @Test fun anOrdinaryStreamComesThroughAsItIs() = assertArrayEquals(plain, read(source(plain), 0).second)

    private class Track(val type: Int) : TrackOutput {
        var format: Format? = null; var samples = 0; var bytes = 0; val times = mutableListOf<Long>(); val data = ByteArrayOutputStream()
        override fun format(format: Format) { this.format = format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val b = ByteArray(length); val n = input.read(b, 0, length); if (n > 0) { bytes += n; data.write(b, 0, n) }; return n
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val b = ByteArray(length); data.readBytes(b, 0, length); bytes += length; this.data.write(b)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) { samples++; times += timeUs }
    }

    private class Out : ExtractorOutput {
        val tracks = linkedMapOf<Int, Track>()
        override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { Track(type) }
        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) {}
    }

    @Test fun theNormalPlayerReadsADisc() {
        val s = source(disc)
        s.open(DataSpec(Uri.parse("https://example.com/00042.m2ts")))
        val out = Out()
        val ts = BluRay.tsExtractor(SafeSubtitleParserFactory())
        assertTrue(ts.sniff(DefaultExtractorInput(source(disc).also { it.open(DataSpec(Uri.parse("https://example.com/00042.m2ts"))) }, 0, plain.size.toLong())))
        ts.init(out)
        val input = DefaultExtractorInput(s, 0, C.LENGTH_UNSET.toLong())
        while (ts.read(input, PositionHolder()) == Extractor.RESULT_CONTINUE) Unit
        val mimes = out.tracks.values.map { it.format?.sampleMimeType }
        assertEquals(listOf("video/avc", "audio/ac3", "audio/vnd.dts"), mimes)
        assertTrue(out.tracks.values.all { it.samples > 50 })
        // The track numbers in the ids are what the disc's languages go by.
        assertTrue(out.tracks.values.first { it.type == C.TRACK_TYPE_AUDIO }.format!!.id!!.endsWith("/4352"))
        assertNull(BluRay.unreadable)
    }

    @Test fun pictureSubtitlePiecesArePutTogether() {
        val out = Out()
        val r = BluRay.PictureSubtitles("eng")
        r.createTracks(out, TsPayloadReader.TrackIdGenerator(1, 0x1200, 0x2000))
        fun piece(type: Int, vararg d: Int) = byteArrayOf(type.toByte(), (d.size shr 8).toByte(), d.size.toByte()) + d.map { it.toByte() }
        val pieces = listOf(piece(0x16, 1, 2, 3), piece(0x17, 4), piece(0x80))
        fun send(at: Long, p: ByteArray) { r.packetStarted(at, 0); r.consume(ParsableByteArray(p)); r.packetFinished(false) }
        pieces.forEachIndexed { i, p -> send(5_000_000L - i, p) }
        val t = out.tracks.values.single()
        assertEquals("application/pgs", t.format!!.sampleMimeType); assertEquals("en", t.format!!.language)
        assertEquals(listOf(5_000_000L), t.times)
        assertArrayEquals(pieces.reduce { a, b -> a + b }, t.data.toByteArray())
        pieces.forEach { send(9_000_000L, it) }
        assertEquals(2, t.samples)
    }

    /** A TrueHD track's Dolby Digital packets are told from its TrueHD ones. */
    @Test fun dolbyDigitalInsideTrueHd() {
        fun pes(vararg body: Int) = (listOf(0, 0, 1, 0xFD, 0, 0, 0x81, 0x80, 5, 0x21, 0, 1, 0, 1) + body.toList()).map { it.toByte() }.toByteArray()
        assertTrue(pes(0x0B, 0x77, 1, 2).let { BluRay.startsDolbyDigital(it, 0, it.size) })
        assertFalse(pes(0xA0, 0x4E, 1, 2, 0xF8, 0x72).let { BluRay.startsDolbyDigital(it, 0, it.size) })
        assertFalse(BluRay.startsDolbyDigital(byteArrayOf(1, 2, 3), 0, 3))
    }

    @Test fun discLanguages() {
        fun stream(pid: Int, vararg info: Int) = listOf(pid shr 8, pid and 0xFF, info.size) + info.toList()
        fun l(s: String) = s.map { it.code }.toIntArray()
        val streams = stream(0x1011, 0x24, 0x81, 0, 0, 0) + stream(0x1100, 0x83, 0x61, *l("eng")) + stream(0x1101, 0x81, 0x61, *l("spa")) + stream(0x1200, 0x90, *l("fra"), 0)
        val program = listOf(0, 0, 0, 0, 1, 0, 4, 0)
        val b = "HDMV0300".map { it.code } + listOf(0, 0, 0, 40, 0, 0, 0, 44, 0, 0, 0, 0) + List(24) { 0 } + listOf(0, 0, 0, 0, 0) + 1 + program.drop(4).let { listOf(0, 0, 0, 0, 1, 0, 4, 0) } + streams
        val got = DiscLanguages.parse(b.map { it.toByte() }.toByteArray())
        assertEquals(listOf(DiscLanguages.Stream(0x1100, 0x83, "eng"), DiscLanguages.Stream(0x1101, 0x81, "spa"), DiscLanguages.Stream(0x1200, 0x90, "fra")), got)
        assertTrue(DiscLanguages.parse(ByteArray(10)).isEmpty())
    }

    // ---- MKV line counts and names

    private fun el(id: Long, body: ByteArray): ByteArray {
        val i = generateSequence(id) { it shr 8 }.takeWhile { it > 0 }.map { it.toByte() }.toList().reversed().toByteArray()
        return i + byteArrayOf(0x08) + ByteArray(4) { k -> (body.size shr (24 - 8 * k)).toByte() } + body
    }
    private fun n(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

    @Test fun linesPerTrackFromAnMkv() {
        fun track(num: Int, uid: Int) = el(0xAE, el(0xD7, n(num)) + el(0x73C5, n(uid)))
        fun tag(uid: Int, count: String) = el(0x7373, el(0x63C0, el(0x63C5, n(uid))) + el(0x67C8, el(0x45A3, "NUMBER_OF_FRAMES-eng".toByteArray()) + el(0x4487, count.toByteArray())))
        val tracks = el(0x1654AE6B, track(3, 700) + track(4, 701))
        val tags = el(0x1254C367, tag(700, "40") + tag(701, "2900"))
        fun seek(at: Int) = el(0x114D9B74, el(0x4DBB, el(0x53AB, byteArrayOf(0x12, 0x54, 0xC3.toByte(), 0x67)) + el(0x53AC, n(at))))
        val at = seek(0).size + tracks.size
        val head = MkvCounts.head(el(0x1A45DFA3, ByteArray(4)) + el(0x18538067, seek(at) + tracks + tags))!!
        assertEquals(mapOf(3 to 40, 4 to 2900), head.counts)
        assertEquals(mapOf(3 to 40, 4 to 2900), MkvCounts.tags(tags + ByteArray(20), head.numbers))
        assertEquals((el(0x1A45DFA3, ByteArray(4)).size + 9 + at).toLong(), head.tagsAt)
        assertNull(MkvCounts.head(disc.copyOf(1000)))
        assertTrue(TrackNames.likelyForced(40, 2900)); assertFalse(TrackNames.likelyForced(2500, 2900)); assertFalse(TrackNames.likelyForced(3, 20))
    }

    @Test fun aGroupsTagIsLeftOut() {
        val btm = listOf("BTM DD 5.1", "BTM TrueHD Atmos", "BTM Commentary", "BTM", "BTM")
        assertEquals("BTM", TrackNames.sharedTag(btm))
        assertNull(TrackNames.withoutTag("BTM", "BTM"))
        assertEquals("Commentary", TrackNames.withoutTag("BTM Commentary", "BTM"))
        assertNull(TrackNames.sharedTag(listOf("English", "English SDH", "English Forced")))
        assertNull(TrackNames.sharedTag(listOf("Full", "Full", "Full")))
        assertNull(TrackNames.sharedTag(btm + "Netflix"))
        assertEquals(listOf("English 1", "French", "English 2"), TrackNames.numbered(listOf("English", "French", "English"), { it }) { o, i -> "$o $i" })
    }

    // ---- Sound only discs have

    private fun tracksOf(file: String): List<Track> {
        val b = javaClass.classLoader!!.getResourceAsStream(file)!!.readBytes()
        val s = source(b); s.open(DataSpec(Uri.parse("https://example.com/1.m2ts")))
        val out = Out(); val ts = BluRay.tsExtractor(SafeSubtitleParserFactory())
        ts.init(out)
        val input = DefaultExtractorInput(s, 0, C.LENGTH_UNSET.toLong())
        while (ts.read(input, PositionHolder()) == Extractor.RESULT_CONTINUE) Unit
        return out.tracks.values.toList()
    }

    private fun steady(t: Track, stepUs: Long) = t.times.zipWithNext().forEach { (a, b) -> assertEquals("gap", stepUs.toDouble(), (b - a).toDouble(), 60.0) }

    @Test fun trueHdAndUncompressedSound() {
        val tracks = tracksOf("disc2.m2ts")
        val thd = tracks.first { it.format?.sampleMimeType == "audio/true-hd" }
        assertEquals(6, thd.format!!.channelCount); assertEquals(48_000, thd.format!!.sampleRate)
        assertTrue("${thd.samples} samples", thd.samples > 130)
        steady(thd, 16 * 40 * 1_000_000L / 48_000)
        // Every sample starts whole: the first one with a sync.
        assertEquals(0xF8.toByte(), thd.data.toByteArray()[4])
        val pcm = tracks.first { it.format?.sampleMimeType == "audio/raw" }
        assertEquals(6, pcm.format!!.channelCount); assertEquals(48_000, pcm.format!!.sampleRate)
        assertEquals(C.ENCODING_PCM_16BIT, pcm.format!!.pcmEncoding)
        assertEquals(2.0, pcm.bytes / 12.0 / 48_000, 0.1)
        // The test tone is only in the bass channel, which discs store last and Android wants fourth.
        val d = pcm.data.toByteArray()
        fun loud(c: Int) = (0 until d.size / 12).maxOf { f -> kotlin.math.abs((d[f * 12 + c * 2 + 1].toInt() shl 8) or (d[f * 12 + c * 2].toInt() and 0xFF)) }
        assertTrue(loud(3) > 1000); for (c in listOf(0, 1, 2, 4, 5)) assertTrue("speaker $c", loud(c) < 50)
    }

    @Test fun plainDtsComesWhole() {
        val dts = tracksOf("disc.m2ts").first { it.format?.sampleMimeType == "audio/vnd.dts" }
        steady(dts, 512 * 1_000_000L / 48_000)
    }

    @Test fun dtsHdStaysTogether() {
        val core = tracksOf("disc.m2ts").first { it.format?.sampleMimeType == "audio/vnd.dts" }.data.toByteArray()
        val size = androidx.media3.extractor.DtsUtil.getDtsFrameSize(core)
        // The DTS-HD part: its sync, a byte, then 2 bits number, 1 bit short sizes, 8 bits header size and 16 bits whole size, less one each.
        val more = ByteArray(700) { 0x11 }
        val bits = (31L shl 29) or (699L shl 13)
        listOf(0x64, 0x58, 0x20, 0x25, 0).forEachIndexed { i, v -> more[i] = v.toByte() }
        for (i in 0 until 5) more[5 + i] = (bits shr (32 - 8 * i)).toByte()
        assertEquals(700, com.adamsbuilds.valflix.player.DiscSound.Dts.restSize(more, 0))
        for (hd in listOf(true, false)) {
            val out = Out(); val r = com.adamsbuilds.valflix.player.DiscSound.Dts("eng", hd)
            r.createTracks(out, TsPayloadReader.TrackIdGenerator(1, 0x1100, 0x2000))
            for (n in 0 until 5) {
                r.packetStarted(1_000_000L + n * 10_666L, 0); r.consume(ParsableByteArray(core.copyOfRange(n * size, (n + 1) * size))); r.packetFinished(false)
                r.packetStarted(1_000_000L + n * 10_666L, 0); r.consume(ParsableByteArray(more.copyOf())); r.packetFinished(false)
            }
            val t = out.tracks.values.single()
            assertEquals(if (hd) "audio/vnd.dts.hd" else "audio/vnd.dts", t.format!!.sampleMimeType)
            assertEquals(4, t.samples)
            assertEquals(4 * (if (hd) size + 700 else size), t.bytes)
            assertEquals(listOf(1_000_000L, 1_010_666L, 1_021_332L, 1_031_998L), t.times)
        }
    }

    @Test fun trueHdLayouts() {
        val c = com.adamsbuilds.valflix.player.DiscSound.TrueHd
        assertEquals(2, c.channels(1 shl 15)); assertEquals(6, c.channels(0xF shl 15)); assertEquals(8, c.channels((0xF shl 15) or 0x4F))
        assertEquals(8, com.adamsbuilds.valflix.player.SoundSystem.channels(listOf(listOf(2), listOf(2, 6, 8)), 0))
        assertEquals(2, com.adamsbuilds.valflix.player.SoundSystem.channels(listOf(emptyList()), 0))
    }

    // ---- Movies split over several files

    private fun playlist(vararg items: Pair<String, Int>): ByteArray {
        fun b4(v: Int) = List(4) { (v shr (24 - 8 * it)) and 0xFF }
        val body = items.flatMap { (clip, sec) -> val i = clip.map { it.code } + "M2TS".map { it.code } + listOf(0, 1, 0) + b4(27_000_000) + b4(27_000_000 + sec * 45_000) + List(12) { 0 }; listOf(0, i.size) + i }
        return ("MPLS0300".map { it.code } + b4(40) + List(28) { 0 } + b4(body.size + 6) + listOf(0, 0, 0, items.size, 0, 0) + body).map { it.toByte() }.toByteArray()
    }

    @Test fun aSplitMovieIsPutInOrder() {
        val parts = com.adamsbuilds.valflix.player.DiscParts
        val movie = parts.parse(playlist("00055" to 3000, "00012" to 2400, "00031" to 1800))
        assertEquals(listOf("00055" to 3_000_000L, "00012" to 2_400_000L, "00031" to 1_800_000L), movie.map { it.clip to it.ms })
        val loop = parts.parse(playlist(*Array(9) { "00055" to 3000 }))
        val short = parts.parse(playlist("00055" to 3000))
        val extras = parts.parse(playlist("00099" to 90_000))
        assertEquals(movie, parts.movie(listOf(loop, short, extras, movie), "00055"))
        assertNull(parts.movie(listOf(extras), "00055"))
        assertTrue(parts.parse(ByteArray(30)).isEmpty())
    }

    @Test fun allThePiecesGetTheirLinks() = kotlinx.coroutines.runBlocking {
        val parts = com.adamsbuilds.valflix.player.DiscParts
        assertEquals("edl://%9%http://a/;%9%http://b/", parts.joined(listOf(com.adamsbuilds.valflix.player.DiscParts.Part("http://a/", 1), com.adamsbuilds.valflix.player.DiscParts.Part("http://b/", 2))))
        // One big file and small extras: nothing is asked for.
        val asked = mutableListOf<String>()
        parts.reset()
        parts.find(listOf("D/BDMV/STREAM/00001.m2ts" to 60L, "D/BDMV/STREAM/00002.m2ts" to 1L, "D/BDMV/PLAYLIST/00800.mpls" to 1L), { it.first }, { it.second }, "D/BDMV/STREAM/00001.m2ts" to 60L) { asked += it.first; null }
        assertTrue(asked.isEmpty()); assertTrue(parts.parts.isEmpty())
    }
}
