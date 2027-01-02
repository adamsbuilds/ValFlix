package com.adamsbuilds.valflix.player

/**
 * How long a copy gets to start playing. Most start within a few seconds (7 at the slowest of nearly all in testers'
 * logs); one that opens but never sends the video would otherwise show the spinner for good.
 */
class StartWait {
    private var waited = 0L
    private var grewAt = 0L
    private var loaded = 0L

    /** Another copy is opening. */
    fun reset() { waited = 0L; grewAt = 0L; loaded = 0L }

    /**
     * [elapsed] more ms of waiting for it (time it isn't trying, paused or in the background, isn't counted), with
     * [loadedMs] of video in so far. The seconds waited once it's had long enough: 20, or 60 while video is still
     * coming in. Null until then.
     */
    fun over(elapsed: Long, loadedMs: Long): Long? {
        waited += elapsed.coerceIn(0L, 1_000L)
        if (loadedMs > loaded) { loaded = loadedMs; grewAt = waited }
        val coming = loaded > 0 && waited - grewAt < COMING_MS
        return if (waited >= MOST_MS || waited >= LONG_MS && !coming) waited / 1000 else null
    }

    companion object {
        const val LONG_MS = 20_000L
        const val MOST_MS = 60_000L
        private const val COMING_MS = 5_000L
    }
}
