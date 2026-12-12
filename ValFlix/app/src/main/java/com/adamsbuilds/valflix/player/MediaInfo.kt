package com.adamsbuilds.valflix.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import java.util.Locale

/** A heading and its rows in the player's Info panel. */
data class InfoSection(val title: String, val rows: List<Pair<String, String>>)

/** Plain-words descriptions of a stream's formats for the Info panel (and the log). */
object MediaInfo {
    private fun hex(s: String?) = s?.toIntOrNull(16)
    private fun dec(s: String?) = s?.trimStart { !it.isDigit() }?.toIntOrNull()

    /** "HEVC Main 10 @ L5.1 High tier", "H.264 High @ L4.1", "AV1 Main @ L5.0", "Dolby Vision profile 8.1 (HEVC)"… */
    fun videoCodec(f: Format): String {
        val mime = f.sampleMimeType
        val codecs = f.codecs?.split(',')?.map { it.trim() }.orEmpty()
        val c = codecs.firstOrNull { it.startsWith("dvh") || it.startsWith("dav1") || it.startsWith("dva") }
            ?: codecs.firstOrNull().orEmpty()
        val p = c.split('.')
        val tag = p.firstOrNull().orEmpty()
        return when {
            tag in setOf("dvhe", "dvh1", "dav1", "dvav", "dva1") || mime == MimeTypes.VIDEO_DOLBY_VISION -> {
                val profile = dec(p.getOrNull(1))
                val level = dec(p.getOrNull(2))
                val base = when (tag) { "dav1" -> "AV1"; "dvav", "dva1" -> "H.264"; else -> "HEVC" }
                "Dolby Vision" + (profile?.let { " profile $it" } ?: "") + (level?.let { ", level $it" } ?: "") + " ($base)"
            }
            tag == "hvc1" || tag == "hev1" || mime == MimeTypes.VIDEO_H265 -> {
                val profile = when (dec(p.getOrNull(1))) { 1 -> "Main"; 2 -> "Main 10"; 3 -> "Main Still"; 4 -> "Range Extensions"; else -> null }
                val lv = p.getOrNull(3)
                val level = lv?.drop(1)?.toIntOrNull()?.let { "%.1f".format(Locale.US, it / 30.0) }
                val tier = when (lv?.firstOrNull()) { 'H' -> " High tier"; else -> "" }
                listOfNotNull("HEVC", profile, level?.let { "@ L$it$tier" }).joinToString(" ")
            }
            tag == "avc1" || tag == "avc3" || mime == MimeTypes.VIDEO_H264 -> {
                val s = p.getOrNull(1)
                val profile = when (hex(s?.take(2))) {
                    66 -> "Baseline"; 77 -> "Main"; 88 -> "Extended"; 100 -> "High"; 110 -> "High 10"; 122 -> "High 4:2:2"; 244 -> "High 4:4:4"; else -> null
                }
                val level = hex(s?.takeLast(2))?.takeIf { s?.length == 6 }?.let { "%.1f".format(Locale.US, it / 10.0) }
                listOfNotNull("H.264", profile, level?.let { "@ L$it" }).joinToString(" ")
            }
            tag == "av01" || mime == MimeTypes.VIDEO_AV1 -> {
                val profile = when (p.getOrNull(1)?.toIntOrNull()) { 0 -> "Main"; 1 -> "High"; 2 -> "Professional"; else -> null }
                val idx = p.getOrNull(2)?.take(2)?.toIntOrNull()
                val level = idx?.let { "${2 + (it shr 2)}.${it and 3}" }
                val tier = if (p.getOrNull(2)?.endsWith("H") == true) " High tier" else ""
                listOfNotNull("AV1", profile, level?.let { "@ L$it$tier" }).joinToString(" ")
            }
            tag == "vp09" || mime == MimeTypes.VIDEO_VP9 -> {
                val profile = p.getOrNull(1)?.toIntOrNull()?.let { "profile $it" }
                val level = p.getOrNull(2)?.toIntOrNull()?.let { "@ L%.1f".format(Locale.US, it / 10.0) }
                listOfNotNull("VP9", profile, level).joinToString(" ")
            }
            mime == MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
            mime == MimeTypes.VIDEO_VC1 -> "VC-1"
            mime == MimeTypes.VIDEO_MP4V -> "MPEG-4 Part 2"
            mime == MimeTypes.VIDEO_VP8 -> "VP8"
            else -> mime?.substringAfter('/') ?: c.ifBlank { "?" }
        }
    }

    /** "HDR10 (PQ)", "HLG", "Dolby Vision", "SDR". */
    fun dynamicRange(f: Format): String {
        val dv = f.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION ||
            f.codecs?.split(',')?.any { it.trim().let { c -> c.startsWith("dvh") || c.startsWith("dav1") || c.startsWith("dva") } } == true
        val base = when (f.colorInfo?.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> "HDR10 (PQ)"
            C.COLOR_TRANSFER_HLG -> "HLG"
            else -> "SDR"
        }
        return if (dv) "Dolby Vision" + if (base != "SDR") " with $base base" else "" else base
    }

    fun colour(f: Format): String? {
        val ci = f.colorInfo ?: return null
        val space = when (ci.colorSpace) { C.COLOR_SPACE_BT2020 -> "BT.2020"; C.COLOR_SPACE_BT709 -> "BT.709"; C.COLOR_SPACE_BT601 -> "BT.601"; else -> null }
        val transfer = when (ci.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> "PQ"; C.COLOR_TRANSFER_HLG -> "HLG"; C.COLOR_TRANSFER_SDR -> "SDR (BT.709)"; C.COLOR_TRANSFER_SRGB -> "sRGB"
            else -> null
        }
        val range = when (ci.colorRange) { C.COLOR_RANGE_LIMITED -> "limited range"; C.COLOR_RANGE_FULL -> "full range"; else -> null }
        return listOfNotNull(space, transfer, range).joinToString(" · ").ifBlank { null }
    }

    /** 8 / 10 / 12 bit, from the colour info or the codec string. */
    fun bitDepth(f: Format): Int? {
        f.colorInfo?.lumaBitdepth?.takeIf { it > 0 }?.let { return it }
        val c = f.codecs.orEmpty()
        return when {
            c.startsWith("hvc1.2") || c.startsWith("hev1.2") -> 10
            c.startsWith("av01.") -> c.split('.').getOrNull(3)?.toIntOrNull()
            c.startsWith("vp09.") -> c.split('.').getOrNull(3)?.toIntOrNull()
            c.startsWith("avc1.6e") || c.startsWith("avc1.6E") -> 10
            c.startsWith("dvh") -> 10
            else -> null
        }
    }

    fun audioCodec(f: Format): String = when (f.sampleMimeType) {
        MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus with Atmos (E-AC3 JOC)"
        MimeTypes.AUDIO_E_AC3 -> "Dolby Digital Plus (E-AC3)"
        MimeTypes.AUDIO_AC3 -> "Dolby Digital (AC3)"
        MimeTypes.AUDIO_AC4 -> "Dolby AC-4"
        MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
        MimeTypes.AUDIO_DTS -> "DTS"
        MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
        MimeTypes.AUDIO_DTS_EXPRESS -> "DTS Express"
        MimeTypes.AUDIO_DTS_X -> "DTS:X"
        MimeTypes.AUDIO_AAC -> "AAC" + (f.codecs?.let { c -> when { c.endsWith(".5") -> " HE"; c.endsWith(".29") -> " HE v2"; c.endsWith(".2") -> " LC"; else -> "" } } ?: "")
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_ALAC -> "ALAC"
        MimeTypes.AUDIO_MPEG -> "MP3"
        MimeTypes.AUDIO_RAW -> "PCM"
        else -> f.sampleMimeType?.substringAfter('/') ?: "?"
    }

    fun channels(n: Int): String? = when {
        n <= 0 -> null
        n == 1 -> "Mono"
        n == 2 -> "Stereo"
        n == 3 -> "2.1"
        n == 6 -> "5.1"
        n == 7 -> "6.1"
        n == 8 -> "7.1"
        else -> "$n channels"
    }

    fun kbps(bps: Int): String? = bps.takeIf { it > 0 }?.let { if (it >= 1_000_000) "%.1f Mb/s".format(Locale.US, it / 1e6) else "${it / 1000} kb/s" }

    fun fps(f: Float): String? = f.takeIf { it > 0f }?.let { "%.3f".format(Locale.US, it).trimEnd('0').trimEnd('.') + " fps" }

    /** Software decoders (ValFlix's own or Android's): everything else is the device's hardware. */
    fun isSoftware(decoder: String): Boolean {
        val d = decoder.lowercase(Locale.ROOT)
        return d.startsWith("c2.android") || d.startsWith("omx.google") || "ffmpeg" in d || "dav1d" in d || "libgav1" in d || d.startsWith("lib")
    }

    fun decoder(name: String?): String? = name?.let { "$it (${if (isSoftware(it)) "software" else "hardware"})" }
}
