package com.adamsbuilds.valflix.player

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.adamsbuilds.valflix.core.AppLog

/** What video this device can decode, for skipping and ranking sources it can't play. */
@androidx.annotation.OptIn(UnstableApi::class)
object Codecs {
    /** Short name for a video format, for messages. */
    fun label(mime: String?, codecs: String?): String = when {
        mime == MimeTypes.VIDEO_AV1 || codecs?.startsWith("av01") == true -> "AV1"
        mime == MimeTypes.VIDEO_H265 -> "HEVC"
        mime == MimeTypes.VIDEO_H264 -> "H.264"
        mime == MimeTypes.VIDEO_VP9 -> "VP9"
        mime == MimeTypes.VIDEO_VC1 -> "VC-1"
        mime == MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
        else -> mime?.substringAfter('/')?.uppercase() ?: "this"
    }

    /** True when this device has a hardware (or system) decoder for 1080p AV1. Worked out once. */
    val av1HardwareAt1080p: Boolean by lazy { av1Hardware(1920, 1080) }

    /** True when this device has a hardware (or system) decoder for 4K AV1. */
    val av1HardwareAt4k: Boolean by lazy { av1Hardware(3840, 2160) }

    /**
     * ValFlix's own AV1 decoder (dav1d) is bundled and loads here. It runs on the CPU: comfortable at
     * 1080p on a SHIELD-class device, too heavy for 4K.
     */
    val av1Software: Boolean by lazy {
        runCatching {
            Class.forName("androidx.media3.decoder.av1.Dav1dLibrary").getMethod("isAvailable").invoke(null) as Boolean
        }.getOrDefault(false)
    }

    /** True when 1080p AV1 plays here, on either decoder. Worked out once. */
    val av1At1080p: Boolean by lazy {
        val ok = av1HardwareAt1080p || av1Software
        AppLog.i(
            "player",
            "AV1 1080p decoding on this device: ${if (av1HardwareAt1080p) "yes (hardware)" else if (av1Software) "yes (ValFlix's decoder)" else "no"}" +
                " · 4K: ${if (av1HardwareAt4k) "yes" else "no"}",
        )
        ok
    }

    /** True when an AV1 video of this size plays smoothly here (software only up to 1080p-ish). */
    fun av1Plays(width: Int, height: Int): Boolean =
        if (width > 2560 || height > 1440) av1HardwareAt4k else av1At1080p

    private fun av1Hardware(w: Int, h: Int): Boolean = runCatching {
        MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_AV1, false, false)
            .any { it.isVideoSizeAndRateSupportedV21(w, h, 23.976) }
    }.getOrDefault(false)

    /**
     * True when the TV's H.264 decoder handles 10-bit (High 10, "Hi10P"), which many anime releases
     * use and most TVs can't play. Worked out once.
     */
    val avcHigh10: Boolean by lazy {
        val ok = runCatching {
            MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_H264, false, false).any { info ->
                info.profileLevels.any { it.profile == android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10 }
            }
        }.getOrDefault(false)
        AppLog.i("player", "10-bit H.264 decoding on this device: ${if (ok) "yes" else "no"}")
        ok
    }

    private val av1Name = Regex("""(?i)(?<![a-z0-9])av1(?![a-z0-9])""")
    private val uhdName = Regex("""(?i)(?<![a-z0-9])(2160p|4k|uhd)(?![a-z0-9])""")
    private val avcName = Regex("""(?i)(?<![a-z0-9])(x\.?264|h\.?264|avc)(?![a-z0-9])""")
    private val tenBitName = Regex("""(?i)(?<![a-z0-9])(10[ ._-]?bits?|hi10p?)(?![a-z0-9])""")
    private val hevcName = Regex("""(?i)(?<![a-z0-9])(x\.?265|h\.?265|hevc)(?![a-z0-9])""")

    private val discName = Regex("""(?i)(\.iso$|(?<![a-z0-9])(iso|bdmv|bd(25|50|66|100))(?![a-z0-9]))""")
    private val discComplete = Regex("""(?i)(?<![a-z0-9])complete(?![a-z0-9]).*blu-?ray|blu-?ray.*(?<![a-z0-9])complete(?![a-z0-9])""")
    private val discEncode = Regex("""(?i)(?<![a-z0-9])(remux|x\.?26[45]|bdrip|brrip|encode|web-?dl|webrip)(?![a-z0-9])""")
    private val discBluray = Regex("""(?i)(?<![a-z0-9])(uhd[ ._-])?blu-ray(?![a-z0-9]).*(?<![a-z0-9])(hevc|avc|vc-?1|mpeg-?2)(?![a-z0-9])""")

    /**
     * A full Blu-ray disc (ISO image or disc folder), which ValFlix can't play: named ISO, BDMV,
     * BD25/50/66/100, "COMPLETE … BLURAY", or the scene disc style "UHD.Blu-ray.2160p…HEVC…" with
     * no sign of a remux or an encode.
     */
    fun isFullDisc(name: String): Boolean =
        discName.containsMatchIn(name) ||
            ((discComplete.containsMatchIn(name) || discBluray.containsMatchIn(name)) && !discEncode.containsMatchIn(name))

    /** A release whose name says it's AV1. */
    fun isAv1(name: String): Boolean = av1Name.containsMatchIn(name)

    /** A release whose name says it's 10-bit H.264 (Hi10P). */
    fun isHi10(name: String): Boolean =
        Regex("""(?i)hi10p?""").containsMatchIn(name) ||
            (avcName.containsMatchIn(name) && tenBitName.containsMatchIn(name) && !hevcName.containsMatchIn(name))

    /**
     * Why this release won't play smoothly here, going by its name (null = nothing known against it):
     * AV1 beyond what this device decodes, or 10-bit H.264 on a TV without it.
     */
    fun unsupportedReason(name: String): String? = when {
        isFullDisc(name) -> "FULL DISC"
        isAv1(name) && uhdName.containsMatchIn(name) && !av1HardwareAt4k -> "4K AV1"
        isAv1(name) && !av1At1080p -> "AV1"
        isHi10(name) && !avcHigh10 -> "10-BIT H.264"
        else -> null
    }

    /** Torrents opened here before whose video this device's decoders can't play, by hash: names don't always say. */
    object CantPlay {
        const val KEY = "device.cant_play"
        fun all(prefs: com.adamsbuilds.valflix.core.Prefs): Map<String, String> =
            prefs.str(KEY).split('\n').mapNotNull { l -> l.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        fun add(prefs: com.adamsbuilds.valflix.core.Prefs, key: String, why: String) {
            val hash = key.substringBefore('@').lowercase()
            if (hash.isBlank() || ':' in hash) return
            val known = all(prefs)
            if (known[hash] == why) return
            prefs.set(KEY, ((known - hash).toList() + (hash to why)).takeLast(300).joinToString("\n") { "${it.first}\t${it.second}" })
        }
    }

    private val oldName = Regex("""(?i)\.(avi|divx|wmv|asf|flv|rm|rmvb|ogm|mpg|mpeg|vob)$""")

    /** A file name (or link) ending in an old format the backup player reads better: AVI, WMV, MPG... */
    fun isOldFile(name: String?): Boolean = name != null && oldName.containsMatchIn(name.substringBefore('?').trim())

    /**
     * Old video (Xvid/DivX and its relatives), or a DVD-style MPG. The normal player gets an AVI's sound times
     * wrong (every piece at 0:00), so a skip stalled for many seconds.
     */
    fun isOldVideo(f: androidx.media3.common.Format): Boolean =
        f.sampleMimeType in OLD_VIDEO || f.containerMimeType == MimeTypes.VIDEO_PS || f.containerMimeType == MimeTypes.VIDEO_FLV

    private val OLD_VIDEO = setOf(MimeTypes.VIDEO_MP4V, MimeTypes.VIDEO_MP42, MimeTypes.VIDEO_MP43, MimeTypes.VIDEO_H263, MimeTypes.VIDEO_DIVX)

    /** 10-bit H.264 by its codec string (profile 110, "High 10"). */
    fun isHigh10(f: androidx.media3.common.Format): Boolean =
        f.sampleMimeType == MimeTypes.VIDEO_H264 && (f.codecs ?: "").lowercase().startsWith("avc1.6e")

    /**
     * True when none of the video tracks can go to this device's decoders. A file that only goes
     * past a decoder's stated limits (4K60 HEVC on a SHIELD, say) still counts as playable: those
     * usually play, and a real decoder failure hands over to the backup player then. 10-bit H.264
     * doesn't count on TVs without it: their decoders take it and then fail or show garbage.
     * [video]: each video track's support (C.FORMAT_*) and format.
     */
    fun videoUnplayable(video: List<Pair<Int, androidx.media3.common.Format>>): Boolean =
        video.isNotEmpty() && video.all { (support, f) ->
            support < androidx.media3.common.C.FORMAT_EXCEEDS_CAPABILITIES || (isHigh10(f) && !avcHigh10)
        }

    /**
     * AV1 bigger than this device decodes smoothly (4K without hardware AV1). Its software decoders
     * (ValFlix's, and mpv's) can't keep up with that.
     */
    fun av1TooHeavy(f: androidx.media3.common.Format): Boolean =
        label(f.sampleMimeType, f.codecs) == "AV1" && !av1Plays(f.width, f.height)
}
