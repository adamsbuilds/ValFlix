package com.adamsbuilds.valflix

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.player.Listening
import com.adamsbuilds.valflix.player.Sound
import com.adamsbuilds.valflix.player.SoundMode
import com.adamsbuilds.valflix.player.SoundProcessor
import com.adamsbuilds.valflix.ui.clockText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Settings › TV & Sound › Listening on, and the clock. */
@RunWith(RobolectricTestRunner::class)
class ListeningTest {
    @After fun reset() { Listening.on = Listening.AUTO; Sound.mode = SoundMode.ORIGINAL }

    private fun t(mime: String, ch: Int, label: String? = null) = Format.Builder().setSampleMimeType(mime).setChannelCount(ch).setLabel(label).build()
    private val thd = MimeTypes.AUDIO_TRUEHD; private val dd = MimeTypes.AUDIO_AC3; private val hd = MimeTypes.AUDIO_DTS_HD

    @Test fun tvSpeakersTakeTheLighterCopy() {
        val tv = Listening.TV
        assertEquals(1, Listening.better(tv, 0, listOf(t(thd, 8), t(dd, 6)), emptySet()))
        assertEquals(1, Listening.better(tv, 0, listOf(t(thd, 8, "BTM TrueHD Atmos 7.1"), t(dd, 6, "BTM DD 5.1"), t(dd, 2, "BTM DD 2CH")), emptySet()))
        assertEquals(1, Listening.better(tv, 0, listOf(t(thd, 8, "| Original |"), t(dd, 6, "| Original, AC3 core |")), emptySet()))
        // A stereo track isn't a copy of the surround one, and another dub isn't the same track.
        assertNull(Listening.better(tv, 0, listOf(t(thd, 8), t(dd, 2)), emptySet()))
        assertNull(Listening.better(tv, 0, listOf(t(hd, 6, "Dubbed"), t(dd, 6, "Voice-over, Gavrilov")), emptySet()))
        // Already light: stays.
        assertNull(Listening.better(tv, 0, listOf(t(dd, 6), t(dd, 6)), emptySet()))
    }

    @Test fun aSoundbarGetsWhatItTakes() {
        val s = Listening.SURROUND; val tracks = listOf(t(thd, 8), t(dd, 6), t(hd, 8))
        assertEquals(1, Listening.better(s, 0, tracks, setOf("dd")))
        assertEquals(2, Listening.better(s, 0, tracks, setOf("dd", "dts", "dtshd")))
        assertNull(Listening.better(s, 0, tracks, setOf("dd", "truehd")))
        assertNull(Listening.better(s, 0, tracks, emptySet()))
        assertNull(Listening.better(Listening.AUTO, 0, tracks, setOf("dd")))
    }

    /** A "Compatibility Track" is the same audio in a simpler format, whatever else its name says about the copy. */
    @Test fun compatibilityTracks() {
        val ddp = MimeTypes.AUDIO_E_AC3
        val en = listOf(t(thd, 8, "Original | Blu-Ray"), t(ddp, 6, "Original | Compatibility Track"))
        assertNull(Listening.better(Listening.AUTO, 0, en, setOf("dd", "ddp")))
        assertEquals(1, Listening.better(Listening.TV, 0, en, emptySet()))
        assertNull(Listening.better(Listening.SURROUND, 0, en, setOf("dd", "ddp", "truehd")))
        assertEquals(1, Listening.better(Listening.SURROUND, 0, en, setOf("dd", "ddp")))
        assertNull(Listening.better(Listening.SURROUND, 0, en, setOf("dd")))
        assertNull(Listening.better(Listening.SURROUND, 0, en, emptySet()))
        // A named dub and one without that name could be different ones.
        val ru = listOf(t(thd, 8, "DUB | Custom | Пифагор"), t(ddp, 6, "DUB | Compatibility Track"))
        assertNull(Listening.better(Listening.TV, 0, ru, emptySet())); assertNull(Listening.better(Listening.SURROUND, 0, ru, setOf("ddp")))
    }

    /** Plays [frames] of 5.1 with [speaker] at [level] through the mix-down, and returns the loudest of each side at the end. */
    private fun mix(speaker: Int, level: Int): Pair<Int, Int> {
        val p = SoundProcessor()
        assertEquals(2, p.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT)).channelCount); p.flush()
        val n = 9_600
        val b = ByteBuffer.allocateDirect(n * 12).order(ByteOrder.nativeOrder())
        for (f in 0 until n) for (c in 0 until 6) b.putShort(if (c == speaker) (if (f / 24 % 2 == 0) level else -level).toShort() else 0)
        b.flip(); p.queueInput(b)
        val o = p.output; var l = 0; var r = 0
        while (o.remaining() >= 4) { val x = o.short.toInt(); val y = o.short.toInt(); if (o.position() > n * 2) { l = maxOf(l, abs(x)); r = maxOf(r, abs(y)) } }
        return l to r
    }

    @Test fun surroundIsMixedDownWithoutLevelling() {
        Listening.on = Listening.TV
        assertTrue(Sound.changesSound)
        val (l, r) = mix(2, 10_000)
        assertEquals("voices on both sides", l, r)
        // Quiet stays as much quieter as it was.
        assertEquals(10.0, l / mix(2, 1_000).first.toDouble(), 0.2)
        // Voices are louder than the same level from behind, which stays on its own side.
        val (bl, br) = mix(4, 10_000)
        assertTrue(l > bl * 1.8); assertEquals(0, br)
        // Stereo is left alone.
        assertFalse(SoundProcessor().apply { configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)) }.isActive)
        Listening.on = Listening.AUTO
        assertFalse(Sound.changesSound)
        assertFalse(SoundProcessor().apply { configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT)) }.isActive)
    }

    @Test fun whatATvIsPluggedIntoStaysWithIt() {
        assertFalse(Prefs.transferable("play.listening")); assertFalse(Prefs.transferable("play.hdr"))
        assertTrue(Prefs.transferable("ui.clock"))
    }

    @Test fun noHdrPutsSdrFirst() {
        val prefs = Prefs(org.robolectric.RuntimeEnvironment.getApplication())
        prefs.hdrPriority = emptyList(); assertEquals(emptyList<String>(), prefs.hdrOrder)
        prefs.set("play.hdr", "none"); assertEquals(listOf("SDR"), prefs.hdrOrder)
        prefs.hdrPriority = listOf("DV", "SDR", "HDR"); assertEquals(listOf("SDR", "DV", "HDR"), prefs.hdrOrder)
        prefs.set("play.hdr", "auto"); assertEquals(listOf("DV", "SDR", "HDR"), prefs.hdrOrder)
    }

    @Test fun clock() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val at = (21 * 60 + 5) * 60_000L
        assertEquals("9:05" to "PM", clockText(at, false, utc)); assertEquals("21:05" to "", clockText(at, true, utc))
        assertEquals("12:05" to "AM", clockText(5 * 60_000L, false, utc))
    }
}
