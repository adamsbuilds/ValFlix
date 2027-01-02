package com.adamsbuilds.valflix

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import com.adamsbuilds.valflix.player.DolbyVision
import com.adamsbuilds.valflix.player.FileRate
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The frame rate an MKV says it has, known before anything plays. */
@RunWith(RobolectricTestRunner::class)
class FileRateTest {
    @Test fun theUsualRates() {
        assertEquals(23.976f, FileRate.of(41_708_333), 0.001f)
        assertEquals(24f, FileRate.of(41_666_666), 0.001f)
        assertEquals(25f, FileRate.of(40_000_000), 0.001f)
        assertEquals(59.94f, FileRate.of(16_683_333), 0.001f)
    }

    /** Rounded to a whole millisecond, or nothing sensible: measured from the frames instead. */
    @Test fun noGuessing() {
        assertEquals(0f, FileRate.of(42_000_000), 0f)
        assertEquals(0f, FileRate.of(41_000_000), 0f)
        assertEquals(0f, FileRate.of(0), 0f)
        assertEquals(0f, FileRate.of(1_000_000), 0f)
    }

    private fun el(id: Long, body: ByteArray): ByteArray {
        var i = id; val head = ArrayList<Byte>()
        while (i > 0) { head.add(0, (i and 0xff).toByte()); i = i shr 8 }
        return head.toByteArray() + byteArrayOf((0x40 or (body.size shr 8)).toByte(), body.size.toByte()) + body
    }
    private fun num(id: Long, v: Long) = el(id, ByteArray(4) { (v shr (24 - 8 * it)).toByte() })
    private fun str(id: Long, v: String) = el(id, v.toByteArray())

    @Test fun readFromAnMkv() {
        fun track(n: Long, type: Long, codec: String, frameNs: Long, more: ByteArray) =
            el(0xAE, num(0xD7, n) + num(0x73C5, n) + num(0x83, type) + num(0x23E383, frameNs) + str(0x86, codec) + more)
        val sound = track(1, 2, "A_AC3", 32_000_000, el(0xE1, num(0x9F, 2)))
        val video = track(2, 1, "V_VP9", 41_708_333, el(0xE0, num(0xB0, 1920) + num(0xBA, 1080)))
        val file = el(0x1A45DFA3, str(0x4282, "matroska")) +
            el(0x18538067, el(0x1549A966, num(0x2AD7B1, 1_000_000)) + el(0x1654AE6B, sound + video))
        var at = 0
        val reader = DataReader { buffer, offset, length ->
            val n = minOf(length, file.size - at)
            if (n <= 0) C.RESULT_END_OF_INPUT else { file.copyInto(buffer, offset, at, at + n); at += n; n }
        }
        FileRate.fps = 0f
        val mkv = DolbyVision.Extractors().setSubtitleParserFactory(DefaultSubtitleParserFactory())
            .createExtractors(Uri.EMPTY, emptyMap()).first { it.underlyingImplementation is MatroskaExtractor }
        mkv.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int) = DiscardingTrackOutput()
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        })
        val input = DefaultExtractorInput(reader, 0, file.size.toLong())
        runCatching { repeat(20) { mkv.read(input, PositionHolder()) } }
        assertEquals(23.976f, FileRate.fps, 0.001f)
    }
}
