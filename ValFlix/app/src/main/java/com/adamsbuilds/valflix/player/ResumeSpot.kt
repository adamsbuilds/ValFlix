package com.adamsbuilds.valflix.player

/** Where a play got to, for carrying on with another copy of the same thing. Pure, so it can be tested. */
data class ResumeSpot(
    /** The movie or episode ([com.adamsbuilds.valflix.core.Prefs.progressKey]). */
    val key: String,
    val pos: Long,
    val dur: Long,
    val at: Long,
) {
    private val finished: Boolean get() = dur > 0 && pos >= dur * DONE

    /**
     * Whether the next copy picked on a source page starts here: it was played from that page ([opened]: since when it's
     * been open), or just before it was opened. Asking to start over counts only until something's been played from there.
     */
    fun carriesOn(key: String, opened: Long, startOver: Boolean): Boolean =
        key == this.key && !finished && (at >= opened || !startOver && opened - at < 2 * 60_000L)

    companion object {
        /** From here on it counts as finished, not as a place to resume. */
        const val DONE = 0.92
        /** A copy has to play this long before it can move the saved spot back. */
        const val SETTLED_MS = 60_000L

        /**
         * Another player was asked to start at [asked] and closed at [pos] after [awayMs]: it began at the beginning instead,
         * so where it closed says nothing about your place. Ten minutes in, you've plainly stayed with it.
         */
        fun ignored(asked: Long, pos: Long, awayMs: Long): Boolean =
            asked > 60_000 && pos < asked - 60_000 && pos <= awayMs + 10_000 && awayMs < 10 * 60_000L

        /**
         * The spot to save: [pos], unless it's behind the one there was ([known]) and this has hardly played ([playedMs]).
         * A copy that opened at the wrong place, or turned out to be something else, doesn't cost you your place.
         */
        fun keep(pos: Long, dur: Long, known: Long, playedMs: Long): Long =
            if (playedMs < SETTLED_MS && known > 60_000 && (dur <= 0 || known < dur * DONE) && pos < known - 5_000) known else pos
    }
}
