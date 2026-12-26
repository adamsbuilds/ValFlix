package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.AnimeAudio
import com.adamsbuilds.valflix.scrape.Release
import org.junit.Assert.assertEquals
import org.junit.Test

/** Files in packs that don't give their own quality or say they're dubbed: the torrent and the add-on do. */
class PackQualityTest {
    @Test fun qualityFromTheTorrentOrTheAddOn() {
        assertEquals("1080p", Release.quality("Berserk - 01x01 - The Black Swordsman.mkv", "[BDRemux] Berserk 1997", ""))
        assertEquals("1080p", Release.quality("S01E01 - The Black Swordsman.mkv", "Berserk", "1080p"))
        assertEquals("720p", Release.quality("S01E01.mkv", "Show S01 720p BluRay", "1080p"))
        assertEquals("4K", Release.quality("S01E01.mkv", "Show S01 2160p WEB-DL", ""))
        // What the file says itself always counts; nothing anywhere stays SD.
        assertEquals("720p", Release.quality("Show.S01E01.720p.mkv", "Show S01 1080p", "4K"))
        assertEquals("SD", Release.quality("Show.S01E01.480p.mkv", "Show S01 1080p", "1080p"))
        assertEquals("SD", Release.quality("Show.S01E01.DVDRip.mkv", "Show 1080p", ""))
        assertEquals("SD", Release.quality("S01E01.mkv", "Show S01", ""))
        assertEquals("SD", Release.quality("S01E01.mkv", "Show S01 BDRip", "480p"))
    }

    @Test fun dubsFromTheTorrentOrTheAddOn() {
        assertEquals(0, AnimeAudio.rank("S01E01 - The Black Swordsman.mkv", "dub", "Berserk (Dual Audio)"))
        assertEquals(0, AnimeAudio.rank("S01E01.mkv", "dub", "Show\nDual Audio / x"))
        assertEquals(1, AnimeAudio.rank("Berserk.1997.S01E01.1080p.BluRay.OPUS.mkv", "dub", "Berserk"))
        assertEquals(2, AnimeAudio.rank("[Group] Kenpuu Denki Berserk - S01E01 [1080p BD H.264 FLAC] [Napisy PL].mkv", "dub"))
        assertEquals(1, AnimeAudio.rank("[Group] Show - S01E01 [Napisy PL].mkv", "dub", "", english = false))
        assertEquals(0, AnimeAudio.rank("[Group] Show - 01 (1080p).mkv", "sub"))
    }
}
