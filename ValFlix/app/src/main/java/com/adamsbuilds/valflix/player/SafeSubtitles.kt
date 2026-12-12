package com.adamsbuilds.valflix.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import com.adamsbuilds.valflix.core.AppLog
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Subtitles that can't take playback down with them.
 *
 * Some MKV releases store their subtitle tracks zlib-compressed. Android's player only understands
 * one kind of MKV compression (header stripping), so it hands the compressed bytes straight to the
 * subtitle reader, which then crashes and stops the whole video. Here each subtitle line is
 * unpacked in memory just before it's read (nothing is written to disk), and if a track is broken
 * in some other way its lines are skipped instead of stopping playback.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class SafeSubtitleParserFactory(private val base: SubtitleParser.Factory = DefaultSubtitleParserFactory()) : SubtitleParser.Factory {
    override fun supportsFormat(format: Format): Boolean = base.supportsFormat(format)
    override fun getCueReplacementBehavior(format: Format): Int = base.getCueReplacementBehavior(format)
    override fun create(format: Format): SubtitleParser = SafeSubtitleParser(base.create(format), format)
}

@androidx.annotation.OptIn(UnstableApi::class)
private class SafeSubtitleParser(private val inner: SubtitleParser, private val format: Format) : SubtitleParser {
    private val kind = when (format.sampleMimeType) {
        MimeTypes.TEXT_SSA -> Kind.SSA
        MimeTypes.APPLICATION_SUBRIP -> Kind.SUBRIP
        else -> Kind.OTHER
    }
    private var inflated = 0
    private var failures = 0

    override fun parse(data: ByteArray, offset: Int, length: Int, outputOptions: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>) {
        val bytes = when (kind) {
            Kind.SSA -> unpack(data, offset, length, commas = 2)
            Kind.SUBRIP -> unpack(data, offset, length, newlines = 2)
            Kind.OTHER -> null
        }
        try {
            if (bytes != null) inner.parse(bytes, 0, bytes.size, outputOptions, output)
            else inner.parse(data, offset, length, outputOptions, output)
        } catch (e: Throwable) {
            // A broken line: skip it and keep playing.
            if (failures++ == 0) AppLog.w("subs", "skipping unreadable ${format.sampleMimeType} lines (${format.label ?: format.language ?: "track"}): ${e.javaClass.simpleName}")
        }
    }

    /**
     * The player puts its own timing prefix in front of each line ("Dialogue: 0:00:00:00,0:00:05:63,"
     * for SSA, "1\n00:00:00,000 --> 00:00:05,630\n" for SubRip); after it comes the line from the
     * file, which may be zlib-compressed. Returns the line with that part unpacked, or null when it
     * isn't compressed.
     */
    private fun unpack(data: ByteArray, offset: Int, length: Int, commas: Int = 0, newlines: Int = 0): ByteArray? {
        val end = offset + length
        var i = offset
        var seen = 0
        val marker = if (commas > 0) ','.code.toByte() else '\n'.code.toByte()
        val needed = if (commas > 0) commas else newlines
        while (i < end && seen < needed) {
            if (data[i] == marker) seen++
            i++
        }
        if (seen < needed || i + 2 > end) return null
        // zlib streams start with 0x78 and a header whose two bytes are a multiple of 31.
        val b0 = data[i].toInt() and 0xFF
        val b1 = data[i + 1].toInt() and 0xFF
        if (b0 != 0x78 || (b0 * 256 + b1) % 31 != 0) return null
        val body = runCatching {
            val inflater = Inflater()
            try {
                inflater.setInput(data, i, end - i)
                val out = ByteArrayOutputStream(maxOf(64, (end - i) * 4))
                val buf = ByteArray(4096)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buf)
                    if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } finally {
                inflater.end()
            }
        }.getOrNull() ?: return null
        if (inflated++ == 0) AppLog.i("subs", "unpacking compressed ${format.sampleMimeType} track (${format.label ?: format.language ?: "track"})")
        val prefixLen = i - offset
        return ByteArray(prefixLen + body.size).also {
            System.arraycopy(data, offset, it, 0, prefixLen)
            System.arraycopy(body, 0, it, prefixLen, body.size)
        }
    }

    override fun getCueReplacementBehavior(): Int = inner.cueReplacementBehavior

    override fun reset() = inner.reset()

    private enum class Kind { SSA, SUBRIP, OTHER }
}
