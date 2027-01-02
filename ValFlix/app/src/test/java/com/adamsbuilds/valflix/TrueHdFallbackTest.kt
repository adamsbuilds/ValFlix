package com.adamsbuilds.valflix

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import com.adamsbuilds.valflix.player.AudioDecoders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TrueHdFallbackTest {
    private fun track(mime: String, label: String, lang: String = "en") =
        Format.Builder().setSampleMimeType(mime).setLabel(label).setLanguage(lang).build()

    private val trueHd = track(MimeTypes.AUDIO_TRUEHD, "TrueHD 7.1 Atmos")

    @Test fun theAtmosTrackInTheSameLanguage() {
        val tracks = listOf(trueHd, track(MimeTypes.AUDIO_DTS_HD, "DTS-HD MA 7.1"), track(MimeTypes.AUDIO_AC3, "DD 5.1"),
            track(MimeTypes.AUDIO_E_AC3, "DDP 5.1 Atmos", "fr"), track(MimeTypes.AUDIO_E_AC3, "DDP 5.1 Atmos"))
        assertEquals(4, AudioDecoders.atmosInstead(trueHd, tracks))
    }

    /** Before anything plays: only where Dolby Digital+ goes out as it is and TrueHD doesn't. */
    @Test fun theAtmosTrackFromTheStart() {
        val tracks = listOf(trueHd, track(MimeTypes.AUDIO_E_AC3, "DDP 5.1 Atmos"))
        assertEquals(1, AudioDecoders.atmosInstead(trueHd, tracks, setOf("dd", "ddp")))
        assertNull(AudioDecoders.atmosInstead(trueHd, tracks, setOf("dd", "ddp", "truehd")))
        assertNull(AudioDecoders.atmosInstead(trueHd, tracks, setOf("dd")))
    }

    /** Plain Dolby Digital+ has no Atmos to keep: TrueHD decoded here sounds better. */
    @Test fun noneWithoutAtmos() =
        assertNull(AudioDecoders.atmosInstead(trueHd, listOf(trueHd, track(MimeTypes.AUDIO_E_AC3, "DD+ 5.1 English"))))

    /** Left out only with the same things connected, and looked at again after two weeks. */
    @Test fun trueHdLeftOutIsRemembered() {
        val day = 86_400_000L
        val note = AudioDecoders.noTrueHdNote("HDMI | takes TrueHD", 100 * day)
        assertEquals(true, AudioDecoders.noTrueHd(note, "HDMI | takes TrueHD", 103 * day))
        assertEquals(false, AudioDecoders.noTrueHd(note, "HDMI | takes DD", 103 * day))
        assertEquals(false, AudioDecoders.noTrueHd(note, "HDMI | takes TrueHD", 115 * day))
        assertEquals(false, AudioDecoders.noTrueHd("", "HDMI", 103 * day))
    }

    @Test fun onlyTrueHdAndDtsHdGetTheSmallBuffer() {
        assertEquals(765_625, AudioDecoders.bufferBytes(C.ENCODING_DOLBY_TRUEHD, 765_625, 0, small = false))
        assertEquals(122_880, AudioDecoders.bufferBytes(C.ENCODING_DOLBY_TRUEHD, 765_625, 0, small = true))
        assertEquals(300_000, AudioDecoders.bufferBytes(C.ENCODING_DTS_HD, 2_250_000, 300_000, small = true))
        assertEquals(192_000, AudioDecoders.bufferBytes(C.ENCODING_E_AC3, 192_000, 0, small = true))
    }
}
