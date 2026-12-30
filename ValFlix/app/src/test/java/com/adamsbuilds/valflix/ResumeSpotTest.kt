package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.ResumeSpot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Your place in something, when a copy stops working and another one takes over. */
class ResumeSpotTest {
    private val min = 60_000L
    private val hour = 60 * min

    @Test fun aCopyThatHardlyPlayedDoesntMoveYourPlaceBack() {
        assertEquals(40 * min, ResumeSpot.keep(20 * min, hour, 40 * min, playedMs = 15_000))
        assertEquals(40 * min, ResumeSpot.keep(0, hour, 40 * min, playedMs = 0))
        // Played on, or jumped ahead: that's your place.
        assertEquals(41 * min, ResumeSpot.keep(41 * min, hour, 40 * min, playedMs = 15_000))
        assertEquals(50 * min, ResumeSpot.keep(50 * min, hour, 40 * min, playedMs = 5_000))
        // Gone back on purpose and watched from there.
        assertEquals(20 * min, ResumeSpot.keep(20 * min, hour, 40 * min, playedMs = 2 * min))
        // No place before, or it was finished.
        assertEquals(15_000L, ResumeSpot.keep(15_000, hour, 0, playedMs = 15_000))
        assertEquals(15_000L, ResumeSpot.keep(15_000, hour, 58 * min, playedMs = 15_000))
    }

    /** A player that was asked for your place and started from the beginning instead. */
    @Test fun aPlayerThatIgnoredYourPlaceDoesntMoveIt() {
        assertTrue(ResumeSpot.ignored(asked = 79 * min, pos = 19_000, awayMs = 24_000))
        assertTrue(ResumeSpot.ignored(asked = 34 * min, pos = 3 * min, awayMs = 3 * min + 20_000))
        // It did as asked, you skipped back a bit or well into it, or you stayed with it from the beginning.
        assertFalse(ResumeSpot.ignored(asked = 79 * min, pos = 79 * min + 5_000, awayMs = 7_000))
        assertFalse(ResumeSpot.ignored(asked = 79 * min, pos = 60 * min, awayMs = 2 * min))
        assertFalse(ResumeSpot.ignored(asked = 34 * min, pos = 12 * min, awayMs = 12 * min + 20_000))
        assertFalse(ResumeSpot.ignored(asked = 0, pos = 19_000, awayMs = 24_000))
    }

    @Test fun theNextCopyCarriesOnFromTheLastOne() {
        val opened = 1_000_000_000L
        val spot = ResumeSpot("e:1:2:11", 30 * min, 41 * min, at = opened + 30 * min)
        assertTrue(spot.carriesOn("e:1:2:11", opened, startOver = false))
        // Asked to start over, then a copy failed halfway: on from there, not from the start again.
        assertTrue(spot.carriesOn("e:1:2:11", opened, startOver = true))
        assertFalse(spot.carriesOn("e:1:2:12", opened, startOver = false))
        // The page was opened again just after, or much later (your accounts know better then).
        assertTrue(spot.carriesOn("e:1:2:11", spot.at + 20_000, startOver = false))
        assertFalse(spot.carriesOn("e:1:2:11", spot.at + 20_000, startOver = true))
        assertFalse(spot.carriesOn("e:1:2:11", spot.at + hour, startOver = false))
        assertFalse(ResumeSpot("e:1:2:11", 41 * min, 41 * min, opened + min).carriesOn("e:1:2:11", opened, startOver = false))
    }
}
