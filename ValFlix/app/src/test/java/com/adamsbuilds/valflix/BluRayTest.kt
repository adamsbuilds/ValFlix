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
}
