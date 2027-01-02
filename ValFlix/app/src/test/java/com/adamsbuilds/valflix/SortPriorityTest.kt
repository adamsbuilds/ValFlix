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

    @Test fun dolbyVisionOnly() {
        assertTrue(SortPriority.dolbyOnly(src("Dexter.Resurrection.S02E10.DV.2160p.WEB.h265-GRP")))
        assertTrue(SortPriority.dolbyOnly(src("Movie.2024.2160p.WEB-DL.DoVi.DDP5.1.H.265-GRP")))
        assertFalse(SortPriority.dolbyOnly(src("Movie.2024.2160p.WEB-DL.DV.HDR.DDP5.1.H.265-GRP")))
        assertFalse(SortPriority.dolbyOnly(src("Movie.2024.2160p.WEB-DL.DV.HDR10+.H.265-GRP")))
        assertFalse(SortPriority.dolbyOnly(src("Movie.2020.2160p.UHD.BluRay.REMUX.DV.HEVC.TrueHD-GRP")))
        assertFalse(SortPriority.dolbyOnly(src("Movie.2024.2160p.WEB-DL.HDR.H.265-GRP")))
        assertFalse(SortPriority.dolbyOnly(src("Movie.2024.1080p.WEB-DL.H.264-GRP")))
    }

    @Test fun hdrSaidAsUhdrIsNotDolbyOnly() {
        val s = src("Movie (2026) UHDR+DV cz en.mkv")
        assertTrue(s.tags.toString(), "HDR" in s.tags && "DV" in s.tags)
        assertFalse(SortPriority.dolbyOnly(s))
    }

    @Test fun imaxByName() {
        for (n in listOf("Movie.2026.IMAX.2160p.WEB-DL.HDR", "Movie 2026 iMAX. WEB-DL 2160p", "Movie.2026.IMAX-Enhanced.2160p.WEB", "Movie (2026) [IMAX] 1080p"))
            assertTrue(n, "IMAX" in Release.tags(n))
        assertFalse("IMAX" in Release.tags("Climax.2018.1080p.BluRay"))
        val imax = src("Movie.2026.IMAX.2160p.WEB-DL.HDR"); val other = src("Movie.2026.2160p.WEB-DL.HDR")
        assertEquals(listOf(0, 1), listOf(imax, other).map { SortPriority.imax(it, true) })
        assertEquals(listOf(0, 0), listOf(imax, other).map { SortPriority.imax(it, false) })
    }

    /** Plex says plain HDR for an HDR10+ file; the name says which. Not for one it says has Dolby Vision alone. */
    @Test fun aServersHdr10PlusIsKept() {
        val name = "Movie.2026.IMAX.2160p.WEB-DL.DDP5.1.Atmos.HDR10Plus.H.265-GRP.mkv"
        fun tags(hdr: List<String>?) = com.adamsbuilds.valflix.servers.FileFacts.tags(name, "hevc", hdr, "eac3", "", 6)
        assertTrue(tags(listOf("HDR")).containsAll(listOf("HDR", "HDR10+")))
        assertFalse("HDR10+" in tags(listOf("DV")))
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

    @Test fun onlyVideosCountAsCloudVideos() {
        assertTrue(CloudNames.looksLikeVideo("The.Witcher.S03.ITA.ENG.1080p.NFRip.AAC.x265-Pir8"))
        assertTrue(CloudNames.looksLikeVideo("some.clip.mp4"))
        assertTrue(CloudNames.looksLikeVideo("Dune.Part.Two.2024.2160p.UHD.BluRay.REMUX"))
        assertFalse(CloudNames.looksLikeVideo("Crimson Desert [FitGirl HV Repack]"))
        assertFalse(CloudNames.looksLikeVideo("CleverGet 19.0.0.2 (x64)"))
        assertFalse(CloudNames.looksLikeVideo("Ginga.Force.rar"))
        assertFalse(CloudNames.looksLikeVideo("rolw1"))
    }

    @Test fun cloudFilesMatchLikeScrapedReleases() {
        val q = ScrapeQuery("tt1", isMovie = false, season = 3, episode = 2, title = "The Witcher", year = 2019)
        assertEquals("", NameSearch.releaseMatch("The.Witcher.S03E02.Unbound.2160p.mkv", q))
        assertEquals("season", NameSearch.releaseMatch("The.Witcher.S03.2160p.NF.WEB-DL", q))
        assertNull(NameSearch.releaseMatch("The.Witcher.S03E03.2160p.mkv", q))
        val movie = ScrapeQuery("tt2", isMovie = true, title = "Dune Part Two", year = 2024)
        assertEquals("", NameSearch.releaseMatch("Dune.Part.Two.2024.2160p.REMUX.mkv", movie))
        // Another movie's release under this one's id: not a match (it goes under Hidden).
        val sf = ScrapeQuery("tt27419420", isMovie = true, title = "Street Fighter", year = 2026)
        assertNull(NameSearch.releaseMatch("Street Fighter II: The Animated Movie 1994 [AI Remastered] 1080p", sf))
        assertNull(NameSearch.releaseMatch("Street.Fighter.1994.1080p.BluRay.x264", sf))
        assertEquals("", NameSearch.releaseMatch("Street.Fighter.2026.1080p.WEB-DL.x264", sf))
        // A website in front of the name is skipped.
        assertEquals("", NameSearch.releaseMatch("www.1TamilMV.ceo - Street Fighter (2026) HQ HDRip - 1080p - x264", sf))
        // Dotted titles followed by " - " aren't mistaken for a website.
        val nwh = ScrapeQuery("tt3", isMovie = true, title = "Spider-Man: No Way Home", year = 2021)
        assertEquals("", NameSearch.releaseMatch("Spider-Man.No.Way.Home - 2021 1080p", nwh))
    }

    @Test fun trailersInsidePacksArentPlayed() {
        val movie = ScrapeQuery("tt21357150", isMovie = true, title = "Avengers: Doomsday", year = 2026)
        val teaser = listOf("Мстители [Avengers Doomsday] (2026)/02 AvengersDoomsday_TSR1.2_3840x1600_HEVC.mkv" to 500_000_000L)
        assertNull(com.adamsbuilds.valflix.debrid.FilePick.choose(teaser, { it.first }, { it.second }, movie))
        // A title that has "trailer" in it still plays.
        val tpb = ScrapeQuery("tt0290988", isMovie = false, season = 1, episode = 1, title = "Trailer Park Boys")
        val ep = listOf("Trailer.Park.Boys.S01E01.1080p.mkv" to 900_000_000L)
        assertEquals(ep[0], com.adamsbuilds.valflix.debrid.FilePick.choose(ep, { it.first }, { it.second }, tpb))
    }

    @Test
    fun releasesOnlyInOtherLanguagesAreSpotted() {
        val en = setOf("en")
        val rl = com.adamsbuilds.valflix.scrape.ReleaseLanguage
        assertTrue(rl.foreignOnly("The.Murder.of.JonBenet.Ramsey.s01e01.HD1080p.WEBRip.Rus.RuDub.tv.mkv", en))
        assertTrue(rl.foreignOnly("Clayface.2026.MULTi.TRUEFRENCH.1080p".replace("MULTi.", ""), en))
        assertFalse(rl.foreignOnly("Toy.Story.2.1999.x264.BDRip.1080p.Rus.Eng", en))
        assertFalse(rl.foreignOnly("Clayface.2026.MULTi.VF2.1080p.WEBRip", en))
        assertFalse(rl.foreignOnly("The.French.Dispatch.2021.1080p.WEB-DL", en))
        assertFalse(rl.foreignOnly("Dexter.Resurrection.S01E01.1080p.AMZN.WEB-DL", en))
        // Two-letter codes, in capitals; not when they may be the subtitles'.
        assertTrue(rl.foreignOnly("Spider-Man.Brand.New.Day.2026.PL.Ai.IMAX.1080p.WEB-DL.XviD.AC3-MAXX.mp4", en))
        assertTrue(rl.foreignOnly("Sweetpea.S02E06.PL.1080p.WEB.10bit.6CH.HEVC-Mascipula.mkv", en))
        assertFalse(rl.foreignOnly("Annabelle.2014.BDRip.CZ.EN.1080p.mkv", en))
        assertFalse(rl.foreignOnly("Dexter Resurrection S02 E08-10 PACK sub PL by golasbiseks 72", en))
        assertFalse(rl.foreignOnly("Spider-Man.Brand.New.Day.2026.IMAX.1080p.CORE.WEB-DL.DDP5.1.H.264-LMHD.mkv", en))
        assertFalse(rl.foreignOnly("Some.Show.S01E02.Viva.es.de.pl.1080p.WEB", en))
        // The title's own language counts as wanted (a Korean drama in Korean).
        assertFalse(rl.foreignOnly("Some.Show.S01E01.1080p.WEB.KOR", setOf("en", "ko")))
        assertTrue(com.adamsbuilds.valflix.scrape.AvoidWords.matches("Show.S01E01.RuDub.tv", com.adamsbuilds.valflix.scrape.AvoidWords.parse("rudub, hdcam")))
    }

    /** Season packs made while Marshals was airing: the one with every episode goes first when they're alike. */
    @Test fun fullerPacksGoFirstWhenOtherwiseAlike() {
        val ten = src("Marshals.S01.1080p.A", gb = 3.20).copy(packVideos = 10)
        val twelve = src("Marshals.S01.1080p.B", gb = 3.12).copy(packVideos = 12)
        val all = src("Marshals.S01.1080p.C", gb = 3.12).copy(packVideos = 13)
        val small = src("Marshals.S01.1080p.D", gb = 1.10).copy(packVideos = 13)
        val single = src("Marshals.S01E10.1080p.E", gb = 3.30)
        val order = { l: List<Source>, same: (Source, Source) -> Boolean -> SortPriority.fullerPacks(l, same).map { it.name.last() }.joinToString("") }
        assertEquals("CBAD", order(listOf(ten, twelve, all, small)) { _, _ -> true })
        // Much smaller episodes aren't alike, and a single episode keeps its place.
        assertEquals("AD", order(listOf(ten, small)) { _, _ -> true })
        assertEquals("ECA", order(listOf(single, ten, all)) { _, _ -> true })
        // Something your settings sort by differs: nothing moves.
        assertEquals("ABC", order(listOf(ten, twelve, all)) { _, _ -> false })
    }
}
