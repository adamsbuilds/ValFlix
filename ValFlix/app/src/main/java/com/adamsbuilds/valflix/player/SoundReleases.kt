package com.adamsbuilds.valflix.player

/**
 * Whether earlier sound outputs have been let go of, by the player library's own count (Media3 1.11). A new output that
 * couldn't be set up is tried again once they have. (Up to 1.10 it waited on a second count, which a closing player left too high.)
 */
object SoundReleases {
    private val releasing by lazy {
        runCatching { Class.forName("androidx.media3.exoplayer.audio.AudioTrackAudioOutput").getDeclaredField("pendingReleaseCount").apply { isAccessible = true } }.getOrNull()
    }

    /** Earlier outputs still being let go of; null when the library doesn't say. */
    fun open(): Int? = runCatching { releasing?.getInt(null) }.getOrNull()

    /** For the log. */
    fun words(open: Int? = open()): String = when {
        open == null -> "can't tell if the sound before it was released"
        open > 0 -> "the sound before it isn't released yet ($open still open)"
        else -> "the sound before it is released"
    }
}
