package com.adamsbuilds.valflix.player

import android.net.Uri
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import com.adamsbuilds.valflix.core.AppLog

/**
 * Dolby Vision a TV can't actually do (profile 7 from Blu-ray remuxes on many TVs, Sony's included)
 * would go to its Dolby Vision decoder anyway and come out with wrong colours. Every Dolby Vision
 * profile but 5 carries an ordinary HDR10 (or SDR/HLG) picture underneath, so for those the video is
 * relabelled as plain HEVC/AVC/AV1 and the TV's normal decoder plays that picture with the right colours.
 *
 * Settings › Dolby Vision: "auto" (default) does this only where Dolby Vision can't work anyway (see
 * [baseLayer]); "hdr10" does it for every Dolby Vision file that has such a picture.
 */
@UnstableApi
object DolbyVision {
    @Volatile var mode: String = "auto"

    /** What was changed for the file playing now ("profile 7"), for the Info panel; null when nothing. */
    @Volatile var converted: String? = null

    private val supported = HashMap<Int, Boolean>()

    /** The Dolby Vision profile number from a codecs string ("dvhe.07.06" → 7), or null. */
    fun profile(f: Format): Int? {
        val c = f.codecs?.split(',')?.map { it.trim() }?.firstOrNull { it.startsWith("dvh") || it.startsWith("dva") || it.startsWith("dav1") }
            ?: return null
        return c.split('.').getOrNull(1)?.trimStart('0')?.ifBlank { "0" }?.toIntOrNull()
    }

    private var anyDecoder: Boolean? = null

    /** Whether this device has a Dolby Vision decoder at all. */
    fun hasDecoder(): Boolean = synchronized(supported) {
        anyDecoder ?: runCatching { MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false).isNotEmpty() }
            .getOrDefault(false).also { anyDecoder = it }
    }

    /** Whether one of this device's Dolby Vision decoders lists the profile. */
    fun deviceSupports(profile: Int): Boolean = synchronized(supported) {
        supported.getOrPut(profile) {
            val want = 1 shl profile // CodecProfileLevel.DolbyVisionProfileDvheDtr is 1 shl 4, ...Dvav110 1 shl 10
            runCatching {
                MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false).any { info ->
                    info.capabilities?.profileLevels?.any { it.profile == want } == true
                }
            }.getOrDefault(false)
        }
    }

    /** The plain-codec version of a Dolby Vision video format, or null to leave it as it is. */
    fun baseLayer(f: Format): Format? {
        if (f.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return null
        val p = profile(f) ?: return null
        if (p == 5) AppLog.i("player", "Dolby Vision profile 5: no HDR10 picture in this file")
        val (mime, codecs) = when (p) {
            4, 7, 8 -> MimeTypes.VIDEO_H265 to "hvc1.2.4.L153"
            9 -> MimeTypes.VIDEO_H264 to null
            10 -> MimeTypes.VIDEO_AV1 to null
            else -> return null // profile 5 has nothing to fall back to
        }
        // Automatic only steps in where Dolby Vision can't work anyway: no Dolby Vision decoder at all,
        // or a dual-layer profile (7, 4) the decoder doesn't list. Single-layer profiles (8 and the
        // rest) stay with a Dolby Vision decoder whenever the device has one, so hardware that does
        // Dolby Vision keeps it.
        val change = when (mode) {
            "hdr10" -> true
            else -> !hasDecoder() || (p == 7 || p == 4) && !deviceSupports(p)
        }
        if (!change) return null
        if (converted == null) AppLog.i("player", "Dolby Vision profile $p: ${if (mode == "hdr10") "set to play as HDR10" else if (!hasDecoder()) "no Dolby Vision decoder on this device" else "this TV's Dolby Vision decoder doesn't list it"}, playing the HDR10 picture underneath")
        converted = "profile $p"
        return f.buildUpon().setSampleMimeType(mime).setCodecs(codecs).build()
    }

    /** Every extractor, with Dolby Vision tracks swapped to their base layer when [baseLayer] says so. */
    class Extractors(private val inner: ExtractorsFactory = DefaultExtractorsFactory(), private val name: (Format) -> Format = { it }) : ExtractorsFactory {
        private var subtitles: SubtitleParser.Factory? = null
        private var subtitlesAsText = true
        private var hagc = true
        /** MKVs get the reader that also notes the frame rate ([FileRate]), set up the same way. */
        private fun noting(e: Extractor): Extractor {
            val parser = subtitles
            if (parser == null || e.underlyingImplementation !is MatroskaExtractor) return e
            return FileRate.Mkv(
                parser,
                (if (subtitlesAsText) 0 else MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA) or (if (hagc) 0 else MatroskaExtractor.FLAG_DISABLE_HAGC_METADATA),
            )
        }
        override fun createExtractors(): Array<Extractor> = inner.createExtractors().map { Wrapped(noting(it), name) }.toTypedArray()
        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            inner.createExtractors(uri, responseHeaders).map { Wrapped(noting(it), name) }.toTypedArray()
        @Deprecated("Deprecated in Media3")
        override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
            @Suppress("DEPRECATION") inner.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
            subtitlesAsText = textTrackTranscodingEnabled
            return this
        }
        override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
            inner.setSubtitleParserFactory(subtitleParserFactory)
            subtitles = subtitleParserFactory
            return this
        }
        override fun setParseHagcMetadata(parseHagcMetadata: Boolean): ExtractorsFactory {
            inner.setParseHagcMetadata(parseHagcMetadata)
            hagc = parseHagcMetadata
            return this
        }
        override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory {
            inner.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
            return this
        }
    }

    private class Wrapped(private val e: Extractor, private val name: (Format) -> Format) : Extractor {
        override fun sniff(input: ExtractorInput) = e.sniff(input)
        override fun getSniffFailureDetails() = e.sniffFailureDetails
        override fun init(output: ExtractorOutput) = e.init(Output(output, name))
        override fun read(input: ExtractorInput, seekPosition: PositionHolder) = e.read(input, seekPosition)
        override fun seek(position: Long, timeUs: Long) = e.seek(position, timeUs)
        override fun release() = e.release()
        override fun getUnderlyingImplementation(): Extractor = e.underlyingImplementation
    }

    private class Output(private val o: ExtractorOutput, private val name: (Format) -> Format) : ExtractorOutput {
        override fun track(id: Int, type: Int): TrackOutput = Track(o.track(id, type), name)
        override fun endTracks() = o.endTracks()
        override fun seekMap(seekMap: SeekMap) = o.seekMap(seekMap)
    }

    private class Track(private val t: TrackOutput, private val name: (Format) -> Format) : TrackOutput {
        override fun format(format: Format) = t.format(name(baseLayer(format) ?: format))
        override fun durationUs(durationUs: Long) = t.durationUs(durationUs)
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
            t.sampleData(input, length, allowEndOfInput, sampleDataPart)
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = t.sampleData(data, length, sampleDataPart)
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) =
            t.sampleMetadata(timeUs, flags, size, offset, cryptoData)
    }
}
