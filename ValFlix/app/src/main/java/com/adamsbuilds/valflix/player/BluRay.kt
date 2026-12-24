package com.adamsbuilds.valflix.player

import android.net.Uri
import android.util.SparseArray
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import com.adamsbuilds.valflix.core.AppLog

/**
 * The movie file of a full Blu-ray disc copy (BDMV/STREAM/00042.m2ts) in the normal player. It's an ordinary
 * transport stream with 4 extra bytes before every 188-byte packet, which the player can't read: [Source]
 * takes them out as the file streams in. [Extractors] then reads what discs put in there that the player
 * leaves out on its own: DTS-HD (its DTS part), TrueHD (the Dolby Digital that always comes with it) and
 * picture subtitles.
 */
@OptIn(UnstableApi::class)
object BluRay {
    private const val PACKET = 192
    private const val HEADER = 4
    private const val PLAIN = PACKET - HEADER

    private val name = Regex("""(?i)\.(m2ts|mts)$""")
    fun isDiscFile(file: String?): Boolean = file != null && name.containsMatchIn(file.substringBefore('?').trim())

    /** Something in the file playing that the normal player has no reader for (uncompressed sound, VC-1 video). */
    @Volatile var unreadable: String? = null

    /** Whether a file starting with [b] has the 4 extra bytes. */
    fun hasExtraBytes(b: ByteArray): Boolean {
        fun sync(step: Int, from: Int) = (0..2).all { val i = from + it * step; i < b.size && b[i] == 0x47.toByte() }
        return sync(PACKET, HEADER) && !sync(PLAIN, 0)
    }

    /** Where byte [pos] of the plain stream is in the file. */
    fun toFile(pos: Long): Long = pos / PLAIN * PACKET + HEADER + pos % PLAIN
    /** How much of the plain stream there is before byte [pos] of the file. */
    fun toPlain(pos: Long): Long = pos / PACKET * PLAIN + (pos % PACKET - HEADER).coerceAtLeast(0)

    /** Reads the file without the extra bytes. A file that hasn't got them comes through as it is. */
    class Source(private val upstream: DataSource, private val shared: Factory) : DataSource {
        private var strip = false
        /** Where in a 192-byte packet the next byte from the file is. */
        private var phase = 0

        override fun open(spec: DataSpec): Long {
            strip = shared.extraBytes ?: probe(spec).also { shared.extraBytes = it }
            if (!strip) return upstream.open(spec)
            val from = toFile(spec.position)
            val unset = C.LENGTH_UNSET.toLong()
            val length = if (spec.length == unset || spec.length <= 0) spec.length else toFile(spec.position + spec.length - 1) + 1 - from
            phase = (from % PACKET).toInt()
            val got = upstream.open(spec.buildUpon().setPosition(from).setLength(length).build())
            return if (got == unset) unset else (toPlain(from + got) - spec.position).coerceAtLeast(0)
        }

        private fun probe(spec: DataSpec): Boolean {
            val b = ByteArray(PACKET * 4)
            var n = 0
            try {
                upstream.open(spec.buildUpon().setPosition(0).setLength(b.size.toLong()).build())
                while (n < b.size) { val k = upstream.read(b, n, b.size - n); if (k < 0) break; n += k }
            } finally {
                runCatching { upstream.close() }
            }
            return hasExtraBytes(b.copyOf(n)).also { AppLog.i("player", "disc file: ${if (it) "taking out the extra bytes Blu-rays add" else "no extra bytes, read as it is"}") }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!strip || length == 0) return upstream.read(buffer, offset, length)
            while (true) {
                val n = upstream.read(buffer, offset, length)
                if (n == C.RESULT_END_OF_INPUT) return n
                var i = 0
                var out = offset
                while (i < n) {
                    if (phase < HEADER) {
                        val skip = minOf(HEADER - phase, n - i)
                        i += skip; phase += skip
                    } else {
                        val run = minOf(PACKET - phase, n - i)
                        if (out != offset + i) System.arraycopy(buffer, offset + i, buffer, out, run)
                        out += run; i += run; phase = (phase + run) % PACKET
                    }
                }
                if (out > offset) return out - offset
            }
        }

        override fun addTransferListener(listener: TransferListener) = upstream.addTransferListener(listener)
        override fun getUri(): Uri? = upstream.uri
        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
        override fun close() = upstream.close()
    }

    class Factory(private val inner: DataSource.Factory) : DataSource.Factory {
        /** Whether this file has the extra bytes (null until it's been looked at). */
        @Volatile var extraBytes: Boolean? = null
        override fun createDataSource(): DataSource = Source(inner.createDataSource(), this)
    }

    /** The player's own extractors, with one that knows Blu-ray streams before them. */
    class Extractors : ExtractorsFactory {
        private val others = DefaultExtractorsFactory()
        private var subtitles: SubtitleParser.Factory = SafeSubtitleParserFactory()
        override fun createExtractors(): Array<Extractor> = arrayOf<Extractor>(tsExtractor(subtitles)) + others.createExtractors()
        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            arrayOf<Extractor>(tsExtractor(subtitles)) + others.createExtractors(uri, responseHeaders)
        override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
            subtitles = subtitleParserFactory
            others.setSubtitleParserFactory(subtitleParserFactory)
            return this
        }
    }

    fun tsExtractor(subtitles: SubtitleParser.Factory, flags: Int = 0): TsExtractor {
        unreadable = null
        return TsExtractor(TsExtractor.MODE_SINGLE_PMT, flags, subtitles, TimestampAdjuster(0), Streams(), TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES)
    }

    /** [f] with its language from the disc ([DiscLanguages]); its id is the program and track number ("1/4352"). */
    fun named(f: Format): Format {
        if (!f.language.isNullOrBlank() && f.language != "und") return f
        val lang = DiscLanguages.of(f.id?.substringAfterLast('/')?.toIntOrNull()) ?: return f
        return f.buildUpon().setLanguage(lang).build()
    }

    /** Readers for a disc's streams, by the type numbers Blu-ray uses. */
    private class Streams : TsPayloadReader.Factory {
        private val usual = DefaultTsPayloadReaderFactory(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
        override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> = usual.createInitialPayloadReaders()
        override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? = when (streamType) {
            0x80 -> { unreadable = "uncompressed (LPCM) sound"; null }
            0xEA -> { unreadable = "VC-1 video"; null }
            0x83 -> usual.createPayloadReader(TsExtractor.TS_STREAM_TYPE_AC3, esInfo)?.let { DolbyDigitalOnly(it) }
            0x84 -> usual.createPayloadReader(TsExtractor.TS_STREAM_TYPE_E_AC3, esInfo)
            0x85, 0x86 -> usual.createPayloadReader(TsExtractor.TS_STREAM_TYPE_HDMV_DTS, esInfo)
            0x90 -> PesReader(PictureSubtitles(esInfo.language))
            else -> usual.createPayloadReader(streamType, esInfo)
        }
    }

    /** A TrueHD stream carries the same sound as Dolby Digital in packets of its own: lets only those through. */
    private class DolbyDigitalOnly(private val reader: TsPayloadReader) : TsPayloadReader {
        private var pass = false
        override fun init(timestampAdjuster: TimestampAdjuster, extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) =
            reader.init(timestampAdjuster, extractorOutput, idGenerator)
        override fun seek() { pass = false; reader.seek() }
        override fun consume(data: ParsableByteArray, flags: Int) {
            if (flags and TsPayloadReader.FLAG_PAYLOAD_UNIT_START_INDICATOR != 0) pass = startsDolbyDigital(data.data, data.position, data.limit())
            if (pass) reader.consume(data, flags)
        }
    }

    /** Whether the packet (PES) at [from] holds a Dolby Digital frame: its sync word comes right after the header. */
    fun startsDolbyDigital(b: ByteArray, from: Int, to: Int): Boolean {
        if (from + 9 > to || b[from].toInt() != 0 || b[from + 1].toInt() != 0 || b[from + 2].toInt() != 1) return false
        val body = from + 9 + (b[from + 8].toInt() and 0xFF)
        return body + 1 < to && b[body] == 0x0B.toByte() && b[body + 1] == 0x77.toByte()
    }

    /**
     * Blu-ray picture subtitles (PGS). Each piece of a line comes in a packet of its own; the player's PGS
     * reader wants them together, up to the "end" piece, at the time of the first (when the line shows).
     */
    class PictureSubtitles(private val language: String?) : ElementaryStreamReader {
        private lateinit var output: TrackOutput
        private var set = java.io.ByteArrayOutputStream()
        private var at = C.TIME_UNSET

        override fun seek() { set.reset(); at = C.TIME_UNSET }
        override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
            idGenerator.generateNewId()
            output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_TEXT)
            output.format(
                Format.Builder().setId(idGenerator.formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T)
                    .setSampleMimeType(MimeTypes.APPLICATION_PGS).setLanguage(language).build()
            )
        }
        override fun packetStarted(pesTimeUs: Long, flags: Int) { if (at == C.TIME_UNSET) at = pesTimeUs }
        override fun consume(data: ParsableByteArray) {
            val n = data.bytesLeft()
            set.write(data.data, data.position, n)
            data.skipBytes(n)
            // Never this long: something's wrong with it, start over.
            if (set.size() > 8_000_000) seek()
        }
        override fun packetFinished(isEndOfInput: Boolean) {
            val b = set.toByteArray()
            if (!isWholeSet(b)) return
            if (at != C.TIME_UNSET) {
                output.sampleData(ParsableByteArray(b), b.size)
                output.sampleMetadata(at, C.BUFFER_FLAG_KEY_FRAME, b.size, 0, null)
            }
            seek()
        }
    }

    /** Pieces are a type, a 2-byte length and that many bytes; 0x80 is the end of a set. */
    fun isWholeSet(b: ByteArray): Boolean {
        var i = 0
        while (i + 3 <= b.size) {
            val type = b[i].toInt() and 0xFF
            val next = i + 3 + ((b[i + 1].toInt() and 0xFF) shl 8 or (b[i + 2].toInt() and 0xFF))
            if (type == 0x80 && next <= b.size) return true
            i = next
        }
        return false
    }
}
