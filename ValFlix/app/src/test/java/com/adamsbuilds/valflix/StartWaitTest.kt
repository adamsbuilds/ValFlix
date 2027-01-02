package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.StartWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StartWaitTest {
    /** The seconds it gave up after, in quarter-second ticks, with [loaded] ms in at each moment; null: not in 2 minutes. */
    private fun gaveUp(w: StartWait = StartWait(), loaded: (Long) -> Long): Long? =
        (1..480).firstNotNullOfOrNull { w.over(250, loaded(it * 250L)) }

    @Test fun nothingComingIn() = assertEquals(20L, gaveUp { 0 })

    @Test fun stillLoadingGetsLonger() = assertEquals(60L, gaveUp { it / 100 })

    /** Some came in, then it stopped. */
    @Test fun loadedThenStopped() = assertEquals(20L, gaveUp { it.coerceAtMost(4_000) })

    @Test fun anotherCopyStartsOver() {
        val w = StartWait()
        repeat(70) { assertNull(w.over(250, 0)) }
        w.reset()
        assertEquals(20L, gaveUp(w) { 0 })
    }

    /** When it connected again, and when it then gave up, with [came] bytes in at each moment. */
    private fun quiet(loaded: (Long) -> Long = { 0 }, patient: Boolean = false, came: (Long) -> Long): Pair<Long?, Long?> {
        val w = StartWait(); var at: Long? = null
        for (i in 1..480) {
            val t = i * 250L
            if (w.over(250, loaded(t), patient) != null) return at to t / 1000
            if (w.reconnect(came(t))) { assertNull(at); at = t / 1000 }
        }
        return at to null
    }

    @Test fun aQuietServerIsConnectedToAgainOnce() {
        assertEquals(7L to 17L, quiet { 0 })
        // It sent a little first.
        assertEquals(8L to 18L, quiet { if (it >= 1_000) 400 else 0 })
    }

    /** Easynews getting an old file ready, picked by hand. */
    @Test fun aSlowPlaceIsWaitedFor() {
        assertEquals(7L to 47L, quiet(patient = true) { 0 })
        // It came after half a minute, and plays: no giving up before its own usual limit.
        assertEquals(7L to 67L, quiet(patient = true, loaded = { if (it > 31_000) it / 100 else 0 }) { if (it > 31_000) it else 0 })
    }

    /** Something comes in after all on the new connection: the usual time. */
    @Test fun theNewConnectionGetsItsTime() {
        assertEquals(7L to 27L, quiet { if (it > 10_000) it else 0 })
    }

    /** Still sending (looking for its place in a big file), or video is in and something else holds it up. */
    @Test fun notWhileAnythingComesIn() {
        assertEquals(null to 20L, quiet { it })
        assertEquals(null to 20L, quiet(loaded = { 4_000 }) { 5_000 })
    }

    /** A long gap between two looks (the device was asleep) isn't 20 seconds of waiting. */
    @Test fun aGapIsNotAWait() = assertNull(StartWait().over(600_000, 0))

    /** Plenty loaded and still no start: set up again once, after 7 s of that, and then the usual limit. */
    @Test fun loadedButNotStarting() {
        val w = StartWait()
        var n = 0
        while (!w.setUpAgain(90_000L)) { w.over(250, 90_000L); n++ }
        assertEquals(28, n)
        repeat(60) { w.over(250, 90_000L); assertEquals(false, w.setUpAgain(90_000L)) }
        val slow = StartWait()
        repeat(60) { slow.over(250, 3_000L); assertEquals(false, slow.setUpAgain(3_000L)) }
    }
}
