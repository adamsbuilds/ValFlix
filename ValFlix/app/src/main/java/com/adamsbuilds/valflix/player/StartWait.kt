package com.adamsbuilds.valflix.player

/**
 * How long a copy gets to start playing. Most start within a few seconds (7 at the slowest of nearly all in testers'
 * logs); one that opens but never sends the video would otherwise show the spinner for good.
 */
class StartWait {
    private var waited = 0L
    private var grewAt = 0L
    private var loaded = 0L
    private var bytes = 0L
    private var bytesAt = 0L
    private var again = false
    private var enoughAt = -1L
    private var setUp = false

    /** Another copy is opening. */
    fun reset() { waited = 0L; grewAt = 0L; loaded = 0L; bytes = 0L; bytesAt = 0L; again = false; enoughAt = -1L; setUp = false }

    /**
     * Whether to stop and set the player up again, once per copy: [loadedMs] has been plenty for [HELD_MS] and it still
     * hasn't started, so it isn't the download. The wait starts over with it.
     */
    fun setUpAgain(loadedMs: Long): Boolean {
        if (loadedMs < PLENTY_MS) { enoughAt = -1L; return false }
        if (enoughAt < 0) enoughAt = waited
        if (setUp || waited - enoughAt < HELD_MS) return false
        setUp = true
        waited = 0L; grewAt = 0L; loaded = 0L; bytesAt = 0L; enoughAt = -1L
        return true
    }

    /**
     * Whether to hang up and connect again, once per copy: no video is in, and the server hasn't sent anything at all for
     * [QUIET_MS], though it answered. It often sends right away on a new connection. The wait starts over with it.
     * [total]: bytes that came in so far.
     */
    fun reconnect(total: Long): Boolean {
        if (total != bytes) { bytes = total; bytesAt = waited }
        if (again || loaded > 0 || waited - bytesAt < QUIET_MS) return false
        again = true
        waited = 0L; bytesAt = 0L
        return true
    }

    /**
     * [elapsed] more ms of waiting for it (time it isn't trying, paused or in the background, isn't counted), with
     * [loadedMs] of video in so far. The seconds waited once it's had long enough: 20, or 60 while video is still
     * coming in, or 10 when it connected again and there's still nothing at all. [patient]: then 40, for a
     * place that's known to take half a minute to get an older file ready (Easynews). Null until then.
     */
    fun over(elapsed: Long, loadedMs: Long, patient: Boolean = false): Long? {
        waited += elapsed.coerceIn(0L, 1_000L)
        if (loadedMs > loaded) { loaded = loadedMs; grewAt = waited }
        val coming = loaded > 0 && waited - grewAt < COMING_MS
        if (again && loaded == 0L) {
            if (patient) return if (waited >= PATIENT_MS) waited / 1000 else null
            if (waited - bytesAt >= DEAD_MS) return waited / 1000
        }
        return if (waited >= MOST_MS || waited >= LONG_MS && !coming) waited / 1000 else null
    }

    companion object {
        const val LONG_MS = 20_000L
        const val MOST_MS = 60_000L
        const val QUIET_MS = 7_000L
        const val DEAD_MS = 10_000L
        const val PATIENT_MS = 40_000L
        const val PLENTY_MS = 10_000L
        const val HELD_MS = 7_000L
        private const val COMING_MS = 5_000L
    }
}
