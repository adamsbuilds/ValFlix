package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.SoundBack
import com.adamsbuilds.valflix.player.SoundBack.Now
import org.junit.Assert.assertEquals
import org.junit.Test

/** When the sound starts again after the TV changes its refresh rate. */
class SoundBackTest {
    /** Looked at every 100 ms until it says something. [taken]: whether Dolby is taken at a moment; [changes]: outputs coming and going. */
    private fun run(changes: List<Long>, taken: (Long) -> Boolean): Pair<Now, Long> {
        val s = SoundBack()
        var t = 0L
        while (true) {
            t += 100
            val r = s.look(t, taken(t), changes.lastOrNull { it <= t } ?: -1L)
            if (r != Now.WAIT) return r to t
        }
    }

    @Test fun waitsForTheLinkToComeBack() {
        // As on a tester's TV: gone after half a second, back at once, but Dolby not taken again until a second later.
        assertEquals(Now.READY to 2_600L, run(listOf(500, 550)) { it < 500 || it >= 1_800 })
        // A slow one.
        assertEquals(Now.READY to 4_800L, run(listOf(500, 4_000)) { it < 500 || it >= 4_000 })
        // Nothing seems to happen: still not before two seconds, as it may be about to.
        assertEquals(Now.READY to 2_000L, run(emptyList()) { true })
    }

    @Test fun aLinkThatComesAndGoesHasToSettle() {
        assertEquals(Now.READY to 2_800L, run(listOf(500, 900, 1_500, 2_000)) { it !in 500..899 && it !in 1_500..1_999 })
    }

    @Test fun givesUpInTheEnd() {
        assertEquals(Now.GAVE_UP to 7_000L, run(listOf(500)) { it < 500 })
    }
}
