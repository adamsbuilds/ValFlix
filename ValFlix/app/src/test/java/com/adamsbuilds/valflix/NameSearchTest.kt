package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.Extras
import com.adamsbuilds.valflix.scrape.NameSearch
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NameSearchTest {
    // Attack on Titan S1 E3 (absolute episode 3), as ValFlix asks for it.
    private val aot = ScrapeQuery(
        imdbId = "tt2560140", isMovie = false, season = 1, episode = 3,
        title = "Attack on Titan", aliases = listOf("Shingeki no Kyojin"), absoluteEpisode = 3, isAnime = true,
    )

    @Test fun theRightEpisodeMatches() {
        assertEquals("", NameSearch.absoluteMatch("[SubsPlease] Shingeki no Kyojin - 03 (1080p) [ABCD1234].mkv", aot))
        assertEquals("", NameSearch.absoluteMatch("[Group] Attack on Titan - 03v2 [BD 1080p]", aot))
        assertEquals("season", NameSearch.absoluteMatch("[Batch] Shingeki no Kyojin 01-25 [BD 1080p]", aot))
    }

    @Test fun otherSeasonsAndPartsDont() {
        // The file that played instead of S1 E3: "Part 3" isn't episode 3.
        assertNull(NameSearch.absoluteMatch("[GbR] Shingeki no Kyojin - The Final Season Part 3 - 02 [2160p H.265].mkv", aot))
        assertNull(NameSearch.absoluteMatch("[Group] Shingeki no Kyojin - The Final Season - 03 [1080p]", aot))
        assertNull(NameSearch.absoluteMatch("[Group] Shingeki no Kyojin Season 3 - 03 [1080p]", aot))
        assertNull(NameSearch.absoluteMatch("[Group] Shingeki no Kyojin 2nd Season - 03 [1080p]", aot))
        assertNull(NameSearch.absoluteMatch("[Group] Shingeki no Kyojin - The Final Season 01-16 [Batch]", aot))
        // OADs numbered on their own aren't S1 episodes; a full pack "+ OVA" still is.
        assertNull(NameSearch.absoluteMatch("[LostYears] Attack on Titan OAD (01-08) (WEB 1080p x265 10-bit AAC FLAC) [Dual-Audio]", aot))
        assertEquals("season", NameSearch.absoluteMatch("[Group] Shingeki no Kyojin 01-87 + OVA [BD 1080p]", aot))
    }

    @Test fun seriesPacksWithExtrasArentTrailers() {
        val pack = "[NoobSubs] Attack on Titan～Shingeki no Kyojin Series S1-S4 + OVA + Extras [1080p]"
        assertNull(Extras.trailerReason(pack, listOf("Attack on Titan"), 120.0, isMovie = false))
        // A big file is never treated as a trailer by its words.
        assertNull(Extras.trailerReason("Some.Movie.2024.Sample.Edition.2160p", listOf("Some Movie"), 12.0, isMovie = true))
    }

    @Test fun batchFilesArePicked() {
        fun pick(vararg files: String) = com.adamsbuilds.valflix.debrid.FilePick.pick(files.toList(), { it }, { 1_000L }, aot)
        assertEquals(
            "AoT (Lycan)/[Lycan] Attack on Titan - 03 [1080p].mkv",
            pick("AoT (Lycan)/[Lycan] Attack on Titan - 02 [1080p].mkv", "AoT (Lycan)/[Lycan] Attack on Titan - 03 [1080p].mkv",
                "AoT (Lycan)/[Lycan] Attack on Titan - 63 [1080p].mkv"),
        )
        assertEquals(
            "BD/[Moozzi2] Shingeki no Kyojin S1 - 03 [ 03 ] (BD 1920x1080 x265-10Bit Flac).mkv",
            pick("BD/[Moozzi2] Shingeki no Kyojin S1 - 02 [ 02 ] (BD 1920x1080 x265-10Bit Flac).mkv",
                "BD/[Moozzi2] Shingeki no Kyojin S1 - 03 [ 03 ] (BD 1920x1080 x265-10Bit Flac).mkv"),
        )
        // A season folder that isn't season 1: its "03" is another season's episode.
        assertNull(pick("Season 2/[Group] Attack on Titan - 03.mkv", "Season 2/[Group] Attack on Titan - 04.mkv"))
    }
}
