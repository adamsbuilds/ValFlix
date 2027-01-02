package com.adamsbuilds.valflix.player

/**
 * Keeps the sound output closed while a file opens, until ValFlix has picked the track and the TV is done changing its
 * refresh rate. Otherwise the player may already have opened it for the track it chose itself, and a soundbar is told one
 * format, loses the link, and is told another. Never for long: after [LIMIT_MS] of the sound asking, it opens anyway.
 */
object SoundGate {
    const val LIMIT_MS = 4_000L
    @Volatile private var shut = false
    @Volatile private var askedAt = 0L
    /** It ran out of time, for the log. */
    @Volatile var ranOut = false
        private set

    fun shut() { askedAt = 0L; ranOut = false; shut = true }
    fun open() { shut = false }

    /** The sound would like to open its output: whether it has to wait (it asks again within moments). */
    fun waits(now: Long = System.nanoTime() / 1_000_000): Boolean {
        if (!shut) return false
        if (askedAt == 0L) askedAt = now
        if (now - askedAt < LIMIT_MS) return true
        ranOut = true
        shut = false
        return false
    }
}
