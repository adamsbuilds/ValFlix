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

    /** A long gap between two looks (the device was asleep) isn't 20 seconds of waiting. */
    @Test fun aGapIsNotAWait() = assertNull(StartWait().over(600_000, 0))
}
