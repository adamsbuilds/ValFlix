package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.SoundReleases
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SoundReleasesTest {
    /** The library's count is still where it's looked for (a new version may move it). */
    @Test fun countIsFound() = assertEquals(0, SoundReleases.open())

    @Test fun words() {
        assertTrue("isn't released yet" in SoundReleases.words(1))
        assertEquals("the sound before it is released", SoundReleases.words(0))
        assertTrue("can't tell" in SoundReleases.words(null))
    }

    /** ValFlix's own decoders still fit the player: FFmpeg for sound, dav1d for AV1. */
    @Test fun decodersLoad() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(context, com.adamsbuilds.valflix.player.SyncedRenderersFactory(context)).build()
        val names = (0 until player.rendererCount).map { player.getRenderer(it).name }
        player.release()
        assertTrue("$names", "FfmpegAudioRenderer" in names)
        assertTrue("$names", "Libdav1dVideoRenderer" in names)
    }
}
