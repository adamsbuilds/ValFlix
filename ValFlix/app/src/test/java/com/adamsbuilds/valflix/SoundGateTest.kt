package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.SoundGate
import org.junit.Assert.assertEquals
import org.junit.Test

/** The sound waits for its track and the TV, but never for good. */
class SoundGateTest {
    @Test fun waitsUntilItsOpened() {
        SoundGate.shut()
        assertEquals(true, SoundGate.waits(1_000))
        assertEquals(true, SoundGate.waits(4_900))
        SoundGate.open()
        assertEquals(false, SoundGate.waits(4_950))
        assertEquals(false, SoundGate.ranOut)
    }

    /** Counted from when the sound first asks: a slow file doesn't use it up. */
    @Test fun opensByItselfInTheEnd() {
        SoundGate.shut()
        assertEquals(true, SoundGate.waits(60_000))
        assertEquals(true, SoundGate.waits(63_999))
        assertEquals(false, SoundGate.waits(64_000))
        assertEquals(true, SoundGate.ranOut)
        assertEquals(false, SoundGate.waits(64_010))
        SoundGate.shut()
        assertEquals(false, SoundGate.ranOut)
        SoundGate.open()
    }
}
