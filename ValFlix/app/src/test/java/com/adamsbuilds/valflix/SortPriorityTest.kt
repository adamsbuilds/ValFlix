package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.debrid.CloudNames
import com.adamsbuilds.valflix.debrid.CloudRef
import com.adamsbuilds.valflix.scrape.NameSearch
import com.adamsbuilds.valflix.scrape.Release
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.SortPriority
import com.adamsbuilds.valflix.scrape.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sort priorities, best of each quality, Autoplay limits and cloud name matching. */
class SortPriorityTest {
    private fun src(name: String, hash: String = name, gb: Double = 5.0, cloud: Boolean = false) = Source(
        hash = hash, name = name, provider = "t", sizeGb = gb, seeders = 0,
        quality = Release.quality(name), tags = Release.tags(name),
        cloud = if (cloud) CloudRef("tb", "1", "1", name) else null,
    )

    @Test fun audioCodecAndHdrRanks() {
        val atmos = src("Movie.2020.2160p.UHD.BluRay.REMUX.DV.HDR.HEVC.TrueHD.Atmos.7.1")
        val dts = src("Movie.2020.2160p.BluRay.x265.HDR.DTS-HD.MA.5.1")
        val av1 = src("Movie.2020.1080p.WEB-DL.AV1.DDP5.1")
        assertEquals(0, SortPriority.audio(atmos, listOf("ATMOS", "DTS-HD MA")))
        assertEquals(1, SortPriority.audio(dts, listOf("ATMOS", "DTS-HD MA")))
        assertEquals(2, SortPriority.audio(av1, listOf("ATMOS", "DTS-HD MA")))
        assertEquals(1, SortPriority.codec(av1, listOf("HEVC", "AV1", "AVC")))
        assertEquals(0, SortPriority.hdr(atmos, listOf("DV", "HDR", "SDR")))
        assertEquals(2, SortPriority.hdr(av1, listOf("DV", "HDR", "SDR")))
        // Off (empty) changes nothing.
        assertEquals(0, SortPriority.hdr(av1, emptyList()))
        assertTrue("HDR10+" in Release.tags("Show.S01E01.2160p.WEB-DL.HDR10+.HEVC"))
    }

    @Test fun bestOfEachQualityCountsTorrentsNotRows() {
        val list = (1..7).flatMap { i ->
            // Each torrent is two rows (one per debrid) when Group sources is off.
            listOf(src("Movie.2020.1080p.WEB.x264-G$i", "h$i").copy(pinned = "tb"), src("Movie.2020.1080p.WEB.x264-G$i", "h$i").copy(pinned = "pm"))
        } + src("Movie.2020.2160p.WEB.x265", "k1") + src("Movie.2020.1080p.Cloud.mkv", "c1", cloud = true)
        val (keep, cut) = SortPriority.bestPerQuality(list, 3)
        assertEquals(setOf("h1", "h2", "h3", "k1", "c1"), keep.map { it.hash }.toSet())
        assertEquals(8, cut.size)
        assertEquals(list, SortPriority.bestPerQuality(list, 0).first)
    }

    @Test fun autoplayLimits() {
        val uhd = src("Movie.2020.2160p.WEB.x265", gb = 20.0)
        val fhd = src("Movie.2020.1080p.WEB.x264", gb = 4.0)
        assertFalse(SortPriority.fitsAutoplay(uhd, "1080p", 0.0))
        assertTrue(SortPriority.fitsAutoplay(fhd, "1080p", 0.0))
        assertFalse(SortPriority.fitsAutoplay(fhd, "", 3.0))
        assertTrue(SortPriority.fitsAutoplay(uhd, "", 0.0))
    }

    @Test fun cloudNamesGuessTitles() {
        CloudNames.guess("The.Witcher.S03E02.Unbound.2160p.NF.WEB-DL.DDP5.1.Atmos.DV.HDR.HEVC-SOFCJ.mkv")!!.let {
            assertEquals("The Witcher", it.title); assertTrue(it.tv); assertEquals(3, it.season); assertEquals(2, it.episode)
        }
        CloudNames.guess("Dune.Part.Two.2024.2160p.UHD.BluRay.REMUX.DV.HDR.HEVC.TrueHD.Atmos")!!.let {
            assertEquals("Dune Part Two", it.title); assertFalse(it.tv); assertEquals(2024, it.year)
        }
        CloudNames.guess("Breaking Bad Season 2 Complete 1080p")!!.let {
            assertEquals("Breaking Bad", it.title); assertTrue(it.tv); assertEquals(2, it.season); assertNull(it.episode)
        }
        CloudNames.guess("[SubsPlease] Frieren - 03 (1080p) [ABCD1234].mkv")!!.let {
            assertEquals("Frieren", it.title); assertTrue(it.tv)
        }
    }

    @Test fun cloudFilesMatchLikeScrapedReleases() {
        val q = ScrapeQuery("tt1", isMovie = false, season = 3, episode = 2, title = "The Witcher", year = 2019)
        assertEquals("", NameSearch.releaseMatch("The.Witcher.S03E02.Unbound.2160p.mkv", q))
        assertEquals("season", NameSearch.releaseMatch("The.Witcher.S03.2160p.NF.WEB-DL", q))
        assertNull(NameSearch.releaseMatch("The.Witcher.S03E03.2160p.mkv", q))
        val movie = ScrapeQuery("tt2", isMovie = true, title = "Dune Part Two", year = 2024)
        assertEquals("", NameSearch.releaseMatch("Dune.Part.Two.2024.2160p.REMUX.mkv", movie))
    }
}
