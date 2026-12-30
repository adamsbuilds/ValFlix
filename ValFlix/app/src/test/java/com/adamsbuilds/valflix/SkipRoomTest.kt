package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.SkipRoom
import org.junit.Assert.assertEquals
import org.junit.Test

class SkipRoomTest {
    @Test fun aSecondSkipWaitsUntilASecondAndAHalfAfterTheLast() {
        assertEquals(650L, SkipRoom.wait(850)); assertEquals(1_500L, SkipRoom.wait(0))
        assertEquals(0L, SkipRoom.wait(1_500)); assertEquals(0L, SkipRoom.wait(60_000))
    }
    /** The clock was put back meanwhile: never stuck waiting. */
    @Test fun aClockPutBackDoesntHoldSkips() = assertEquals(0L, SkipRoom.wait(-3_600_000))
}
