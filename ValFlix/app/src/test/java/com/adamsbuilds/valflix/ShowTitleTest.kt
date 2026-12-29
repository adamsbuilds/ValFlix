package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.ShowTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Results for a show: other shows with the same episode number are told apart, and the show's own many names never are. */
class ShowTitleTest {
    private fun show(title: String, year: Int, vararg names: String, season: Int = 1) =
        ScrapeQuery("tt1", isMovie = false, season = season, episode = 1, title = title, year = year, names = names.toList(), absoluteEpisode = 1, tmdbId = 7)
    private val berserk = show("Berserk", 1997, "Kenpuu Denki Berserk")

    private fun check(expected: Int, q: ScrapeQuery, vararg names: String) =
        names.forEach { assertEquals("${q.title} <- $it", expected, ShowTitle.look(it, "", q).level) }
    /** What a name ends up as once TMDb has answered. */
    private fun answered(q: ScrapeQuery, name: String, vararg found: Pair<Int, String>) =
        ShowTitle.look(name, "", q).let { ShowTitle.decide(it, q.tmdbId, found.toList()) }

    @Test fun theShowsOwnNames() {
        check(ShowTitle.OK, berserk, "Berserk.S01E01.1080p.BluRay.mkv", "Berserk - S01E01 - Il cavaliere delle tenebre [1080p HEVC]", "[Group] Berserk - 01 [1080p].mkv",
            "Berserk (1997) S01E01 The Black Swordsman.mkv", "Kenpuu Denki Berserk - 01.mkv", "Berserk TV 1997 Complete 1080p")
        check(ShowTitle.OK, show("24", 2001), "24.S01E01.Day.1.1080p.WEB-DL.mkv")
        check(ShowTitle.OK, show("The 100", 2014), "The.100.S01E01.1080p.mkv")
        check(ShowTitle.OK, show("Marvel's Agents of S.H.I.E.L.D.", 2013), "Marvels.Agents.of.SHIELD.S01E01.1080p.mkv")
        check(ShowTitle.OK, show("The Office", 2005), "The.Office.US.S01E01.720p.mkv", "The Office (US) Season 1 Complete")
        check(ShowTitle.OK, show("House", 2004), "House.M.D.S01E01.1080p.mkv")
        check(ShowTitle.OK, show("Pokémon", 1997), "Pokemon.S01E01.mkv", "Pokémon - 001.mkv")
        check(ShowTitle.OK, show("Dan Da Dan", 2024), "[Group] Dandadan - 01 (1080p).mkv", "Dandadan.S01E01.1080p.mkv")
        check(ShowTitle.OK, show("Attack on Titan", 2013, "Shingeki no Kyojin", season = 4), "Attack.on.Titan.The.Final.Season.Part.2.1080p", "Shingeki no Kyojin S04E01", "Attack on Titan 2021 S04E01")
    }

    @Test fun eitherHalfOfATitle() {
        val full = arrayOf("Demon.Slayer.Kimetsu.no.Yaiba.S01E01.Cruelty.2160p.WEB-DL.mkv", "[DB] Kimetsu no Yaiba | Demon Slayer: Kimetsu no Yaiba 01-71 (Season 1+2+3+4+5+Movie) [Dual Audio 10bit BD1080p][HEVC-x265]")
        val halves = arrayOf("Demon.Slayer.S01E01.1080p.BluRay.REMUX.mkv", "Kimetsu.no.Yaiba.S01E01.1080p.BD.HEVC.x265.10bit.Dual.Audio-Group.mkv", "[Group] Kimetsu no Yaiba S01E01 [BD 1080p][AV1].mkv", "[Group] Kimetsu no Yaiba - 01.mkv")
        val slayer = show("Demon Slayer: Kimetsu no Yaiba", 2019)
        check(ShowTitle.OK, slayer, *full); check(ShowTitle.HALF, slayer, *halves)
        // The same with TMDb's list of its names; and its answer agreeing, or missing, never loses one.
        check(ShowTitle.OK, show("Demon Slayer: Kimetsu no Yaiba", 2019, "Kimetsu no Yaiba"), full[0], full[1], halves[1], halves[2], halves[3])
        halves.forEach {
            assertEquals(ShowTitle.OK, answered(slayer, it, 7 to "Demon Slayer: Kimetsu no Yaiba"))
            assertEquals(ShowTitle.HALF, answered(slayer, it))
        }
        // Half of a franchise's name that is a show of its own.
        assertEquals(ShowTitle.OTHER, answered(show("Star Trek: Deep Space Nine", 1993), "Star.Trek.S01E01.mkv", 253 to "Star Trek", 7 to "Star Trek: Deep Space Nine"))
    }

    /** An anime's Japanese name that ValFlix doesn't have: never hidden, and TMDb's answer makes it a full match. */
    @Test fun unfamiliarNamesOfThisShow() {
        for ((title, name) in listOf(
            "Attack on Titan" to "Shingeki.no.Kyojin.S01E01.1080p.mkv", "The Apothecary Diaries" to "[Group] Kusuriya no Hitorigoto - 01.mkv",
            "My Hero Academia" to "Boku.no.Hero.Academia.S01E01.mkv", "Frieren: Beyond Journey's End" to "[Group] Sousou no Frieren - 01 (1080p).mkv",
            "Hell's Paradise" to "Jigokuraku.S01E01.mkv", "Attack on Titan" to "L'attacco.dei.Giganti.S01E01.mkv", "Your Lie in April" to "Shigatsu wa Kimi no Uso - 01.mkv",
        )) {
            val q = show(title, 2013)
            assertTrue(name, ShowTitle.look(name, "", q).level in ShowTitle.DOUBTFUL..ShowTitle.UNKNOWN)
            assertEquals(name, ShowTitle.OK, answered(q, name, 99 to "Something Else", 7 to title))
            // TMDb can't say, or finds only loosely named things: still not called another show.
            assertTrue(name, answered(q, name) < ShowTitle.OTHER)
            assertTrue(name, answered(q, name, 99 to "Something Else Entirely") < ShowTitle.OTHER)
        }
    }

    @Test fun otherShows() {
        val day = "24.S01E01.Day.1_.12_00.A.M..-.1_00.A.M..1080p.WEB-DL.AC3.Dual.Audio.H264.mkv"
        assertEquals("24", ShowTitle.look(day, "", berserk).title)
        assertEquals(ShowTitle.OTHER, answered(berserk, day, 1973 to "24", 11 to "24: Legacy"))
        assertEquals(ShowTitle.OTHER, answered(berserk, "Berserk.of.Gluttony.S01E01.The.Have-Nots.1080p.BluRay.Remux.mkv", 50 to "Berserk of Gluttony"))
        val remake = ShowTitle.look("Berserk.2016.S01E01.1080p.mkv", "", berserk)
        assertEquals(ShowTitle.Fit(ShowTitle.DOUBTFUL, "berserk", 2016), remake)
        assertEquals(ShowTitle.OTHER, ShowTitle.decide(remake, 7, listOf(60 to "Berserk")))
        assertEquals(ShowTitle.OTHER, answered(show("Dexter", 2006), "Dexter.New.Blood.S01E01.mkv", 80 to "Dexter: New Blood", 7 to "Dexter"))
        // The title as a word in another show's episode.
        check(ShowTitle.UNKNOWN, show("Lost", 2004), "Some.Drama.S01E01.Lost.and.Found.1080p.mkv")
    }

    /** A torrent called after the other Berserk, with this one's episode in it. */
    @Test fun theEpisodesOwnTitle() {
        val q = show("Berserk", 2016).copy(episode = 2, episodeName = "The Holy Iron Chain Knights")
        assertEquals(ShowTitle.OK, ShowTitle.look("S01E02 - The Holy Iron Chain Knights.mkv", "Berserk 1997 1080p", q).level)
        assertEquals(ShowTitle.UNKNOWN, ShowTitle.look("S01E02-Resist [D9797DC5].mkv", "Tokyo Revengers 2021", q).level)
        assertEquals(ShowTitle.DOUBTFUL, ShowTitle.look("Berserk.1997.S01E02.mkv", "", q).level)
        assertEquals(ShowTitle.UNKNOWN, ShowTitle.look("24.S01E02.mkv", "", q.copy(episodeName = "Episode 2")).level)
    }

    /** Two shows with exactly the same name: only the episode title tells them apart. */
    @Test fun showsWithTheSameName() {
        val mine = listOf("Night Shift", "The Long Way Home", "Pilot", "Heartbreak")
        val theirs = listOf("All Alone, Or...", "Master of Puppets", "Long Way", "Pilot", "Episode 4", "The Web of Lies")
        fun other(name: String) = ShowTitle.namesakes(name, mine, theirs)
        assertTrue(other("Crash.S02E12.All.Alone.Or.1080p.AMZN.WEB-DL.DDP5.1.H.264.mkv"))
        assertTrue(other("Crash.S02E10.Master.of.Puppets.1080p.WEBRip.x265.mkv"))
        assertTrue(other("Crash S02E06 The Web of Lies 720p"))
        // This show's own, no title, or one any show could have.
        listOf("Crash.S02E01.Night.Shift.1080p.WEB.mkv", "Crash.S02E02.The.Long.Way.Home.2160p.mkv", "Crash.S02E12.1080p.WEB-DL.mkv", "Crash.S02.1080p.WEB-DL",
            "Crash.S02E01.Pilot.1080p.mkv", "Crash.S02E04.Episode.4.1080p.mkv", "Crash.S02E05.Something.Unlisted.1080p.mkv", "Crash.S02E04.Heartbreak.REPACK.1080p.mkv", "S02E12.mkv")
            .forEach { assertTrue(it, !other(it)) }
        // A title both have is no reason to leave a file out.
        assertTrue(!ShowTitle.namesakes("Crash.S01E03.Fallout.Boy.1080p.mkv", listOf("Fallout Boy"), listOf("Fallout Boy")))
    }

    @Test fun nothingToGoBy() {
        check(ShowTitle.UNSAID, berserk, "S01E01.mkv", "Episode 1 - The Black Swordsman.mkv", "01 - The Black Swordsman.mkv", "Берсерк.mkv", "")
        assertEquals(ShowTitle.OK, ShowTitle.look("The Black Swordsman S01E01.mkv", "Berserk (1997) Complete Series 1080p", berserk).level)
        assertEquals(ShowTitle.UNKNOWN, ShowTitle.look("24.S01E01.mkv", "24.S01.1080p.WEB-DL", berserk).level)
        assertEquals(ShowTitle.OK, ShowTitle.look("Anything.2012.mkv", "", ScrapeQuery("tt2", isMovie = true, title = "Berserk", year = 2012)).level)
    }
}
