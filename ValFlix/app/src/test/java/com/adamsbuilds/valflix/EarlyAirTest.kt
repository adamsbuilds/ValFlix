package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.accounts.EarlyAir
import com.adamsbuilds.valflix.accounts.EarlyAir.MazeEpisode
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.Tmdb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate
import java.time.OffsetDateTime

/** Which episodes count as out before TMDb's date (TVmaze has an earlier one). */
@RunWith(RobolectricTestRunner::class)
class EarlyAirTest {
    private val today = LocalDate.of(2026, 12, 22)
    private val now = OffsetDateTime.parse("2026-12-22T18:00:00Z").toInstant().toEpochMilli()
    private fun tmdb(s: Int, e: Int, name: String, date: String) = Episode(s, e, name, "", null, date, 45)
    private fun maze(s: Int, e: Int, name: String, date: String, at: String? = null) =
        MazeEpisode(s, e, name, date, at?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() })
    private fun out(ours: List<Episode>, theirs: List<MazeEpisode>, day: LocalDate = today) = EarlyAir.outEarly(ours, theirs, now, day)

    private val mayfair = listOf(
        tmdb(2, 7, "A Tangled Web", "2025-02-23"), tmdb(2, 8, "The Innocents", "2025-03-02"),
        tmdb(3, 1, "Salem Coven: Witch City", "2026-12-30"), tmdb(3, 2, "Episode 2", "2027-01-06"),
    )
    private val mayfairMaze = listOf(
        maze(2, 7, "A Tangled Web", "2025-02-23"), maze(2, 8, "The Innocents", "2025-03-02"),
        maze(3, 1, "Witch City", "2026-12-21"), maze(3, 2, "TBA", "2026-12-28"), maze(3, 3, "TBA", "2027-01-04"),
    )

    @Test fun aPremiereStreamingNineDaysEarlyIsOut() =
        assertEquals(mapOf((3 to 1) to Tmdb.EarlyOut("2026-12-21")), out(mayfair, mayfairMaze))

    /** Mayfair Witches: out early on the 21st, official on the 30th. It has to stay your next episode after that. */
    @Test fun anEpisodeOutEarlyStaysPastItsOfficialDate() {
        assertTrue(EarlyAir.justOut("2026-12-30", LocalDate.of(2026, 12, 30), already = true))
        assertTrue(EarlyAir.justOut("2026-12-30", LocalDate.of(2027, 1, 1), already = false))
    }

    @Test fun oneOnTonightWaitsForTheProvider() {
        assertFalse(EarlyAir.justOut("2026-12-30", LocalDate.of(2026, 12, 30), already = false))
        assertFalse(EarlyAir.justOut("2027-01-06", LocalDate.of(2027, 1, 1), already = true))
    }

    @Test fun onceAddedItStaysUntilWatched() =
        assertTrue(EarlyAir.justOut("2026-12-30", LocalDate.of(2027, 3, 1), already = true))

    private fun at(day: String) = LocalDate.parse(day).atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

    /** The same on every device, whenever it's opened: by when you last watched the show, not by today. */
    @Test fun outSinceYouLastWatchedCountsForGood() {
        val later = LocalDate.of(2027, 7, 1)
        assertTrue(EarlyAir.justOut("2026-12-30", later, false, at("2025-03-10")))
        // Season 2 marked watched two days after season 3 began.
        assertTrue(EarlyAir.justOut("2026-12-30", later, false, at("2027-01-01")))
        // Long out when you last watched: you stopped there.
        assertFalse(EarlyAir.justOut("2020-01-05", later, false, at("2026-01-01")))
        // Still to come.
        assertFalse(EarlyAir.justOut("2027-07-08", later, false, at("2027-06-30")))
    }

    /** On release day: from TVmaze's exact time, or all day when it only has a date. */
    @Test fun onReleaseDayItGoesByTvmazesTime() {
        val eps = listOf(maze(3, 2, "The Prophecy", "2026-12-22", "2026-12-22T17:00:00Z"), maze(3, 3, "C", "2026-12-22", "2026-12-23T02:00:00Z"), maze(3, 4, "D", "2026-12-22"))
        assertTrue(EarlyAir.onToday(eps, 3, 2, now, today))
        assertFalse(EarlyAir.onToday(eps, 3, 3, now, today))
        assertTrue(EarlyAir.onToday(eps, 3, 4, now, today))
        assertFalse(EarlyAir.onToday(eps, 3, 9, now, today))
    }

    @Test fun anOldEpisodeIsNotJustOut() {
        assertFalse(EarlyAir.justOut("2025-03-02", LocalDate.of(2027, 1, 1), already = false))
        assertFalse(EarlyAir.justOut("", LocalDate.of(2027, 1, 1), already = true))
    }

    @Test fun notBeforeTheEarlierDateItself() = assertTrue(out(mayfair, mayfairMaze, LocalDate.of(2026, 12, 20)).isEmpty())

    /** TVmaze fills in coming weeks with "TBA" and a guessed date: not believed when that day comes. */
    @Test fun aGuessedDateIsNotBelieved() =
        assertEquals(setOf(3 to 1), out(mayfair, mayfairMaze, LocalDate.of(2026, 12, 29)).keys)

    @Test fun withoutATitleOnTmdbTheEpisodeBeforeMustLineUp() {
        val ours = mayfair.map { if (it.season == 3) it.copy(name = "Episode ${it.number}") else it }
        assertEquals(setOf(3 to 1), out(ours, mayfairMaze).keys)
        // TVmaze has one more episode in season 2: numbered differently, so it proves nothing.
        assertTrue(out(ours, mayfairMaze + maze(2, 9, "Bonus", "2025-03-09")).isEmpty())
    }

    @Test fun aDifferentEpisodeUnderTheSameNumberIsNot() {
        val ours = listOf(tmdb(1, 12, "The Long Road", "2025-06-01"), tmdb(1, 13, "Homecoming", "2026-12-30"))
        val theirs = listOf(maze(1, 12, "A New Dawn", "2025-09-01"), maze(1, 13, "The Storm", "2026-12-20"))
        assertTrue(out(ours, theirs).isEmpty())
    }

    @Test fun anExactTimeLaterTodayIsNotOutYet() {
        val ours = listOf(tmdb(1, 1, "Pilot Light", "2026-12-23"))
        assertTrue(out(ours, listOf(maze(1, 1, "Pilot Light", "2026-12-22", "2026-12-23T02:00:00+00:00"))).isEmpty())
        assertEquals(1, out(ours, listOf(maze(1, 1, "Pilot Light", "2026-12-22", "2026-12-22T08:00:00+00:00"))).size)
    }

    /** Never holds anything back: a later date on TVmaze changes nothing, nor one that's long before TMDb's. */
    @Test fun laterOrFarOffDatesAreIgnored() {
        assertTrue(out(listOf(tmdb(1, 1, "Pilot Light", "2026-12-20")), listOf(maze(1, 1, "Pilot Light", "2026-12-28"))).isEmpty())
        assertTrue(out(listOf(tmdb(1, 1, "Pilot Light", "2026-12-30")), listOf(maze(1, 1, "Pilot Light", "2026-06-01"))).isEmpty())
    }

    /** Crossroad Springs: streamed from October, on the TV channel from January. TMDb was changed to the channel's dates. */
    @Test fun aSeasonThatStreamedMonthsBeforeTheChannelIsOut() {
        val titles = listOf("Best Laid Plans", "Waiting at the Station", "Showdown at the Fair", "Unfinished Business", "The Future is Calling")
        val ours = listOf(tmdb(2, 5, "The Waiting Game", "2026-10-03")) + titles.mapIndexed { i, n -> tmdb(2, 6 + i, n, LocalDate.of(2027, 1, 3).plusWeeks(i.toLong()).toString()) }
        val theirs = listOf(maze(2, 5, "The Waiting Game", "2026-10-03")) + titles.mapIndexed { i, n -> maze(2, 6 + i, n, LocalDate.of(2026, 10, 18).plusWeeks(i.toLong()).toString()) }
        assertEquals((6..10).map { 2 to it }.toSet(), out(ours, theirs, LocalDate.of(2027, 1, 2)).keys)
        // Without a title to go by, that far apart proves nothing.
        assertTrue(out(ours.map { it.copy(name = "Episode ${it.number}") }, theirs, LocalDate.of(2027, 1, 2)).isEmpty())
    }

    @Test fun names() {
        assertTrue(EarlyAir.sameName("Salem Coven: Witch City", "Witch City"))
        assertTrue(EarlyAir.sameName("Blood & Bone", "Blood and Bone"))
        assertFalse(EarlyAir.sameName("Episode 2", "Episode 2"))
        assertFalse(EarlyAir.sameName("TBA", "TBA"))
        assertFalse(EarlyAir.sameName("The End", "The Beginning"))
    }

    /** Trakt's progress leaves out an episode it says hasn't aired: its history has it. */
    @Test fun watchedEarlyEpisodesComeFromTraktsHistory() {
        val list = org.json.JSONArray("""[{"id":1,"type":"episode","episode":{"season":3,"number":1,"title":"Witch City"}},
            {"id":2,"type":"episode","episode":{"season":2,"number":8}},{"id":3,"type":"movie","movie":{"title":"x"}}]""")
        assertEquals(setOf("3:1", "2:8"), com.adamsbuilds.valflix.accounts.historyEpisodes(list))
    }

    @Test fun readsTvmaze() {
        val list = EarlyAir.parse(org.json.JSONArray("""[
            {"season":3,"number":1,"name":"Witch City","type":"regular","airdate":"2026-12-21","airtime":"","airstamp":"2026-12-21T17:00:00+00:00","image":{"original":"https://example.com/a.jpg"}},
            {"season":3,"number":null,"name":"Special","type":"insignificant_special","airdate":"2026-12-01","airtime":""}]"""))
        assertEquals(listOf(MazeEpisode(3, 1, "Witch City", "2026-12-21", null, "https://example.com/a.jpg")), list)
        // TVmaze's picture is a whole address; TMDb's are only the end of one.
        assertEquals("https://example.com/a.jpg", Tmdb.img(list[0].picture, "w500"))
        assertEquals("https://image.tmdb.org/t/p/w500/x.jpg", Tmdb.img("/x.jpg", "w500"))
    }
}
