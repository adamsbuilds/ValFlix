package com.adamsbuilds.valflix.player

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi

/**
 * Settings › TV & Sound › Listening on. Many boxes say they play 7.1 whatever they're plugged into, so
 * this can't be worked out from the device:
 *  - AUTO: the file's best track, as before.
 *  - TV: the lighter Dolby Digital or DTS copy of a TrueHD or DTS-HD track, and surround mixed down to
 *    stereo in ValFlix with the voices kept clear (see [SoundProcessor]).
 *  - SURROUND (a soundbar or receiver): the best track that can go to it untouched.
 */
enum class Listening(val key: String, val label: String, val detail: String) {
    AUTO("auto", "Automatic", "Goes by what the device says it can play"),
    TV("tv", "TV speakers", "Surround is mixed down for two speakers, with voices kept clear"),
    SURROUND("surround", "Soundbar or receiver", "Plays the best track your equipment takes as it is");

    @OptIn(UnstableApi::class)
    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: AUTO
        @Volatile var on: Listening = AUTO

        /** Words in a track's name that only say its format or which kind of copy it is, so what's left tells one version from another. */
        private val FORMAT = Regex("""(?i)\b(dolby|digital|plus|surround|atmos|true-?hd|dts(-?(hd|x|es))?|x|hd|ma|hra?|e?-?ac-?3|ddp?|core|compatib\w*(\s+track)?|blu-?ray|lossless|stereo|mono|\d+\s*ch|\d+(\.\d+)+|\d+\s*(kbps|khz|bit))\b|[+:]""")
        private fun version(f: Format) = f.label.orEmpty().replace(FORMAT, " ").lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }.toSet()

        private fun surround(f: Format) = f.channelCount >= 6
        private fun heavy(f: Format) = f.sampleMimeType in setOf(MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_X)

        /** How good a format is once a soundbar or receiver takes it as it is; 0 = it doesn't. */
        private fun rank(f: Format, takes: Set<String>): Int = when (f.sampleMimeType) {
            MimeTypes.AUDIO_TRUEHD -> if ("truehd" in takes) 7 else 0
            MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_X -> if ("dtshd" in takes) 6 else if ("dts" in takes) 3 else 0
            MimeTypes.AUDIO_E_AC3_JOC -> if ("ddp" in takes) 5 else 0
            MimeTypes.AUDIO_E_AC3 -> if ("ddp" in takes) 4 else 0
            MimeTypes.AUDIO_DTS -> if ("dts" in takes) 3 else 0
            MimeTypes.AUDIO_AC3 -> if ("dd" in takes) 2 else 0
            else -> 0
        }

        /**
         * Which of [tracks] (all in the language picked, none of them commentary) to play instead of [playing],
         * or null to stay. Only another format of the same version: a file's second dub isn't a lighter copy of its first.
         */
        fun better(mode: Listening, playing: Int, tracks: List<Format>, takes: Set<String>): Int? {
            val now = tracks.getOrNull(playing) ?: return null
            val same = tracks.indices.filter { version(tracks[it]) == version(now) && (surround(tracks[it]) || !surround(now)) }
            return when (mode) {
                AUTO -> null
                TV -> if (!heavy(now)) null else same.firstOrNull { !heavy(tracks[it]) }
                SURROUND -> same.maxByOrNull { rank(tracks[it], takes) }?.takeIf { rank(tracks[it], takes) > rank(now, takes) }
            }
        }
    }
}
