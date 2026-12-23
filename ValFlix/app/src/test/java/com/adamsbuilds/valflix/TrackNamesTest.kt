package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.TrackNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Track names in other languages, read into plain English. */
class TrackNamesTest {
    @Test fun forcedFlagOnADubIsStillTheMainAudio() {
        // An anime release's English dub, flagged forced and default so players start with it.
        assertFalse(TrackNames.describe("English E-AC-3 2.0", forcedFlag = true).sideAudio)
        assertTrue(TrackNames.describe("English Commentary").sideAudio)
        assertTrue(TrackNames.describe("English Commentary", forcedFlag = true).sideAudio)
        assertTrue(TrackNames.describe("Audio Description").sideAudio)
    }

    @Test fun spanishRelease() {
        val forced = TrackNames.describe("Inglés Forzados")
        assertTrue(forced.forced)
        assertEquals(emptyList<String>(), forced.notes)

        val full = TrackNames.describe("Inglés Completos")
        assertFalse(full.forced)
        assertEquals(listOf("Full"), full.notes)

        val sdh = TrackNames.describe("Inglés Completos (SDH)")
        assertTrue(sdh.sdh)
        assertEquals(listOf("Full", "SDH"), sdh.notes)

        assertEquals(listOf("Spain", "Full"), TrackNames.describe("Castellano Completos").notes)
        assertEquals(listOf("Latin America"), TrackNames.describe("Latino Forzados").notes)
        assertTrue(TrackNames.describe("Latino Forzados").forced)
    }

    @Test fun forcedInOtherLanguages() {
        listOf("Forced", "Français Forcés", "Italiano Forzati", "Português Forçados", "Deutsch Erzwungen",
            "Geforceerd", "Wymuszone", "Форсированные", "Signs & Songs", "Foreign Parts", "English [Forced]")
            .forEach { assertTrue(it, TrackNames.describe(it).forced) }
        listOf("English", "Full", "Complets", "SDH", "English (CC)", "Netflix")
            .forEach { assertFalse(it, TrackNames.describe(it).forced) }
        assertTrue(TrackNames.describe("English", forcedFlag = true).forced)
    }

    @Test fun commentaryAndDescription() {
        assertTrue(TrackNames.describe("Director's Commentary").commentary)
        assertTrue(TrackNames.describe("Comentarios del director").commentary)
        assertTrue(TrackNames.describe("Audio Description").description)
        assertTrue(TrackNames.describe("Audiodescripción").description)
        assertTrue(TrackNames.describe("English AD").description)
        assertTrue(TrackNames.describe("English AD").special)
        assertFalse(TrackNames.describe("English Atmos").special)
        assertFalse(TrackNames.describe("Castellano DTS-HD 5.1").special)
        assertTrue(TrackNames.describe("", roleFlags = androidx.media3.common.C.ROLE_FLAG_COMMENTARY).commentary)
    }

    @Test fun regionsAndLeftovers() {
        assertEquals(listOf("Canada"), TrackNames.describe("VFQ").notes)
        assertEquals(listOf("France"), TrackNames.describe("Français (VFF)").notes)
        assertEquals(listOf("Brazil"), TrackNames.describe("Português (Brasil)").notes)
        assertEquals(listOf("Simplified"), TrackNames.describe("简体中文").notes)
        assertEquals(listOf("Signs & Songs"), TrackNames.describe("Signs & Songs [SubsPlease]").notes.take(1))
        assertEquals(listOf("Honorifics"), TrackNames.describe("English (Honorifics)").notes)
        // Names it doesn't know stay as written.
        assertEquals(listOf("Netflix"), TrackNames.describe("English Netflix").notes)
        assertEquals(listOf("Original"), TrackNames.describe("Original").notes)
    }
}
