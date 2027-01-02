package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.PassOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PassOverTest {
    private val en = listOf("en")

    @Test
    fun aDubInAnotherLanguageIsPassedOver() {
        assertTrue(PassOver.wrongLanguage(listOf("pl"), en, "en"))
        assertFalse(PassOver.wrongLanguage(listOf("es-419", "es", "en"), en, "en"))
    }

    @Test
    fun aForeignFilmInItsOwnLanguageIsFine() {
        // Pan's Labyrinth: Spanish sound, watched with subtitles. Its Polish dub isn't.
        assertFalse(PassOver.wrongLanguage(listOf("es"), en, "es"))
        assertFalse(PassOver.wrongLanguage(listOf("spa"), en, "es"))
        assertTrue(PassOver.wrongLanguage(listOf("pl"), en, "es"))
        // TMDb calls Cantonese "cn"; files say Chinese.
        assertFalse(PassOver.wrongLanguage(listOf("zh"), en, "cn"))
        assertFalse(PassOver.wrongLanguage(listOf("nb"), en, "no"))
    }

    @Test
    fun notWhenItIsntSure() {
        assertFalse(PassOver.wrongLanguage(listOf("pl", null), en, "en"))
        assertFalse(PassOver.wrongLanguage(listOf("und"), en, "en"))
        assertFalse(PassOver.wrongLanguage(listOf("pl"), en, ""))
        assertFalse(PassOver.wrongLanguage(listOf("pl"), emptyList(), "en"))
        assertFalse(PassOver.wrongLanguage(emptyList(), en, "en"))
    }

    @Test
    fun whatGoesToTheBack() {
        fun rank(name: String, hash: String = "a", known: Map<String, String> = emptyMap(), wanted: Set<String> = setOf("en"), fine: Boolean = false) =
            PassOver.rank(name, hash, known, wanted, fine)
        assertEquals(0, rank("Movie.2026.1080p.WEB-DL.H264.mkv"))
        assertEquals(1, rank("Movie.2026.1080p.WEB-DL.XviD.AC3.mp4"))
        assertEquals(1, rank("Show.S01E01.avi"))
        assertEquals(0, rank("Show.S01E01.avi", fine = true))
        assertEquals(2, rank("Movie.2026.PL.1080p.WEB-DL.mkv"))
        // DTS-UHD and nothing else: no sound here.
        assertEquals(1, rank("Shang-Chi.2021.IMAX.2160p.DSNP.WEB-DL.DTS-UHD9.1.DV.H.265-HHWEB.mkv"))
        assertEquals(0, rank("Shang-Chi.2021.IMAX.2160p.DSNP.WEB-DL.DTS-UHD.DDP5.1.Atmos.DV.H.265-X.mkv"))
        assertEquals(0, rank("Movie.2026.2160p.UHD.BluRay.DTS-X.7.1.mkv"))
        // A Spanish film named as Spanish.
        assertEquals(0, rank("El.Laberinto.2006.SPANISH.1080p.mkv", wanted = setOf("en", "es")))
        assertEquals(0, rank("Some.Film.1994.CHINESE.1080p.mkv", wanted = setOf("en", "cn")))
        // Found out on opening it before.
        assertEquals(1, rank("Movie.2026.1080p.mkv", known = mapOf("a" to PassOver.BACKUP)))
        assertEquals(2, rank("Movie.2026.1080p.mkv", known = mapOf("a" to "pl,cs")))
        assertEquals(0, rank("Movie.2026.1080p.mkv", known = mapOf("a" to "pl"), wanted = setOf("en", "pl")))
    }
}
