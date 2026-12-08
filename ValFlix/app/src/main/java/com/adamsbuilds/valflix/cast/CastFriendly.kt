package com.adamsbuilds.valflix.cast

import com.adamsbuilds.valflix.scrape.Source

/**
 * Which files a cast device's own player can actually play. Devices play casts with their built-in
 * player, not ValFlix's, so DTS and TrueHD audio usually come out silent, Chromecasts and Rokus
 * don't take AVI files, and many Rokus (HD models especially) can't play HEVC (x265) video. Before
 * casting, a file that won't work is swapped for one that will.
 */
object CastFriendly {
    enum class Audio { OK, BAD, UNKNOWN }

    private val badAudio = Regex("""(?i)(^|[^a-z])(dts(-?hd|-?x|-?ma|-?es)?|true-?hd)([^a-z]|$)""")
    private val goodAudio = Regex("""(?i)(^|[^a-z])(ddp|dd\+|e-?ac-?3|eac3|dd5|dd2|dd7|ac-?3|aac|dolby\s?digital|opus|mp3)""")
    private val dolbyVision = Regex("""(?i)(^|[^a-z])(dv|dovi|dolby\s?vision)([^a-z]|$)""")
    private val hdr = Regex("""(?i)hdr""")
    private val hevcName = Regex("""(?i)(^|[^a-z0-9])(x\.?265|h\.?265|hevc)([^a-z0-9]|$)""")

    /** HEVC (x265) video, from the player's exact video type when known, else the release name. */
    fun hevc(name: String, videoMime: String? = null): Boolean =
        videoMime?.contains("hevc", true) ?: hevcName.containsMatchIn(name)

    /** The audio named in a release name (a guess: files can't be looked into before they're opened). */
    fun audioFromName(name: String): Audio = when {
        badAudio.containsMatchIn(name) -> Audio.BAD
        goodAudio.containsMatchIn(name) -> Audio.OK
        else -> Audio.UNKNOWN
    }

    /** The audio actually playing (exact, from the player). */
    fun audioFromMime(mime: String?): Audio = when {
        mime == null -> Audio.UNKNOWN
        mime.contains("dts", true) || mime.contains("true-hd", true) || mime.contains("truehd", true) -> Audio.BAD
        else -> Audio.OK
    }

    fun container(nameOrUrl: String): String {
        val n = nameOrUrl.substringBefore('?').lowercase()
        return when {
            n.endsWith(".mp4") || n.endsWith(".m4v") || n.endsWith(".mov") -> "mp4"
            n.endsWith(".mkv") -> "mkv"
            n.endsWith(".avi") -> "avi"
            else -> "other"
        }
    }

    /** Dolby Vision with no HDR10 picture underneath: wrong colours on players without Dolby Vision. */
    fun dolbyVisionOnly(name: String) = dolbyVision.containsMatchIn(name) && !hdr.containsMatchIn(name.replace(Regex("(?i)dolby\\s?vision"), ""))

    /** Whether a file should play properly (with sound) on this kind of device. */
    fun friendly(kind: CastKind, name: String, audio: Audio, videoMime: String? = null, allowHevc: Boolean = false): Boolean {
        if (audio == Audio.BAD) return false
        if (kind == CastKind.ROKU && !allowHevc && hevc(name, videoMime)) return false
        if (container(name) == "avi" && kind != CastKind.DLNA) return false
        if (dolbyVisionOnly(name)) return false
        return true
    }

    /** Lower is better: MP4 first, then MKV with compatible audio named, then the rest, AVI last. */
    fun rank(name: String): Int {
        val c = container(name)
        val audio = audioFromName(name)
        return when {
            c == "mp4" -> 0
            c == "mkv" && audio == Audio.OK -> 1
            c == "avi" -> 3
            else -> 2
        }
    }

    private fun resolution(q: String): Int = Regex("(\\d{3,4})p").find(q)?.groupValues?.get(1)?.toIntOrNull()
        ?: if (q.contains("4k", true)) 2160 else 0

    /**
     * The best cast-friendly source for [kind], or null: ready to play at once (cached or direct),
     * best kind of file first, then the closest picture quality to what's playing (lower before
     * higher), then the bigger file. For a Roku, H.264 is wanted; HEVC only if nothing else suits.
     */
    fun pick(kind: CastKind, sources: List<Source>, playingHash: String?, playingQuality: String): Source? =
        pick(kind, sources, playingHash, playingQuality, allowHevc = false)
            ?: if (kind == CastKind.ROKU) pick(kind, sources, playingHash, playingQuality, allowHevc = true) else null

    private fun pick(kind: CastKind, sources: List<Source>, playingHash: String?, playingQuality: String, allowHevc: Boolean): Source? {
        val want = resolution(playingQuality)
        return sources
            .filter { it.hash != playingHash && (it.cachedOn.isNotEmpty() || it.isDirect) }
            .filter { friendly(kind, it.name, audioFromName(it.name), allowHevc = allowHevc) }
            .sortedWith(
                compareBy<Source>(
                    { rank(it.name) },
                    {
                        val r = resolution(it.quality)
                        when {
                            want == 0 || r == want -> 0
                            r < want -> 1 + (want - r) / 100
                            else -> 50 + (r - want) / 100
                        }
                    },
                    { -it.sizeGb },
                )
            )
            .firstOrNull()
    }
}
