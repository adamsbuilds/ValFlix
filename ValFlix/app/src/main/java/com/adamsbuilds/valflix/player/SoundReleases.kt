package com.adamsbuilds.valflix.player

import java.util.concurrent.atomic.AtomicInteger

/**
 * Whether earlier sound outputs have been let go of, by the player library's own two counts (Media3 1.9.4).
 *
 * [waiting] is what a new output waits for after it couldn't be set up. An output released as its player closes is
 * never taken off that count (the player's thread is gone before the news gets there), so from then on a sound that
 * fails to start isn't tried again and isn't reported either: the spinner stays for good. [open] is taken off where
 * the release really happens, so it's the one to go by, and [tidy] puts the other right.
 */
object SoundReleases {
    private fun field(cls: String) = runCatching {
        Class.forName("androidx.media3.exoplayer.audio.$cls").getDeclaredField("pendingReleaseCount").apply { isAccessible = true }
    }.getOrNull()
    private val waitedOn by lazy { field("DefaultAudioSink") }
    private val releasing by lazy { field("AudioTrackAudioOutput") }

    /** Earlier outputs still being let go of; null when the library doesn't say. */
    fun open(): Int? = runCatching { releasing?.getInt(null) }.getOrNull()

    /** Earlier outputs a new one would wait for; null when the library doesn't say. */
    fun waiting(): Int? = count()?.get()

    private fun count(): AtomicInteger? = runCatching { waitedOn?.get(null) as? AtomicInteger }.getOrNull()

    /** Nothing is being let go of any more, but new outputs would still wait: how many were left over, now cleared. */
    fun tidy(): Int {
        val c = count() ?: return 0
        val left = c.get()
        if (left <= 0 || open() != 0) return 0
        return if (c.compareAndSet(left, 0)) left else 0
    }

    /** For the log. */
    fun words(open: Int? = open(), waiting: Int? = waiting()): String = when {
        open == null || waiting == null -> "can't tell if the sound before it was released"
        open > 0 -> "the sound before it isn't released yet ($open still open)"
        waiting > 0 -> "the sound before it is released, but the player still counts $waiting as open"
        else -> "the sound before it is released"
    }
}
