package com.adamsbuilds.valflix.player

/**
 * Room between two skips with the remote. Every skip closes the sound output and opens a new one; two on top of each
 * other (0.85 s apart) made a soundbar lose Dolby Atmos for the rest of the video.
 */
object SkipRoom {
    const val MS = 1_500L

    /** How long a skip still has to wait when the last one was [sinceLast] ms ago. */
    fun wait(sinceLast: Long): Long = if (sinceLast < 0) 0L else (MS - sinceLast).coerceAtLeast(0L)
}
