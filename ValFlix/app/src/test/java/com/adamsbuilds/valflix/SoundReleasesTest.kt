package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.SoundReleases
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SoundReleasesTest {
    /** The library's counts are still where they're looked for (a new version may move them). */
    @Test fun countsAreFound() {
        assertEquals(0, SoundReleases.open())
        assertEquals(0, SoundReleases.waiting())
    }

    /** One left over from a player that closed: cleared, since nothing is really open. */
    @Test fun leftOverIsCleared() {
        val f = Class.forName("androidx.media3.exoplayer.audio.DefaultAudioSink").getDeclaredField("pendingReleaseCount").apply { isAccessible = true }
        (f.get(null) as AtomicInteger).set(2)
        assertTrue("still counts 2" in SoundReleases.words())
        assertEquals(2, SoundReleases.tidy())
        assertEquals(0, SoundReleases.waiting())
        assertEquals(0, SoundReleases.tidy())
    }

    @Test fun words() {
        assertTrue("isn't released yet" in SoundReleases.words(1, 1))
        assertEquals("the sound before it is released", SoundReleases.words(0, 0))
        assertTrue("can't tell" in SoundReleases.words(null, 0))
    }
}
