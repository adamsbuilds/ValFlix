package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.accounts.NextUp
import com.adamsbuilds.valflix.accounts.NextUp.Position
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.AirMark
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.Episode
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.SeasonInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** The shared next-episode check: what Play starts and the note when there's nothing new. */
class NextUpTest {
    private val today = LocalDate.of(2026, 11, 23)

    /** A show: season number -> air dates of its episodes ("" = no date yet). */
    private class Show(val seasons: Map<Int, List<String>>, val status: String = "Returning Series",
                       val lastAired: AirMark? = null, val nextAiring: AirMark? = null) {
        val details = Details(
            item = MediaItem(MediaType.TV, 1, "Show"), imdbId = null, runtime = 0, genres = emptyList(), logoPath = null,
            tagline = "", certification = "", trailerKey = null,
            seasons = seasons.map { (n, eps) -> SeasonInfo(n, "Season $n", eps.size, null) }.sortedBy { if (it.number == 0) 9999 else it.number },
            cast = emptyList(), recommendations = emptyList(), status = status, lastAired = lastAired, nextAiring = nextAiring,
        )
        val load: suspend (Int) -> List<Episode> = { n ->
            seasons[n].orEmpty().mapIndexed { i, date -> Episode(n, i + 1, "E${i + 1}", "", null, date, 45) }
        }
    }

    private fun aired(n: Int) = List(n) { "2025-0${1 + it % 9}-1${it % 9}" }
    private fun plan(show: Show, pos: Position) = runBlocking { NextUp.plan(show.details, pos, show.load, today) }

    @Test fun midSeasonPlaysTheNextEpisode() {
        val p = plan(Show(mapOf(1 to aired(8))), Position.After(1, 3))
        assertEquals("Play S1 E4", p.label); assertNull(p.note)
    }

    @Test fun finaleMovesOnToTheNextSeason() {
        val p = plan(Show(mapOf(1 to aired(8), 2 to aired(6))), Position.After(1, 8))
        assertEquals("Play S2 E1", p.label); assertFalse(p.rewatch)
    }

    @Test fun finaleOfTheLastSeasonOfAnEndedShowIsFinished() {
        val p = plan(Show(mapOf(1 to aired(8), 5 to aired(8)), status = "Ended"), Position.After(5, 8))
        assertEquals("Rewatch S1 E1", p.label); assertTrue(p.rewatch)
        assertEquals("Series finished", p.note)
        // Opens where Rewatch starts.
        assertEquals(1 to 1, p.landOn)
    }

    @Test fun cancelledCountsAsFinished() {
        val p = plan(Show(mapOf(1 to aired(10)), status = "Canceled"), Position.After(1, 10))
        assertEquals("Series finished", p.note)
    }

    @Test fun betweenSeasonsWithADateSaysWhenTheSeasonStarts() {
        val show = Show(mapOf(1 to aired(8), 2 to listOf("2026-12-04", "2026-12-11")))
        val p = plan(show, Position.After(1, 8))
        assertEquals("Rewatch S1 E1", p.label)
        assertEquals("Season 2 starts Fri, Dec 4", p.note)
        // Opens on the episode that's on its way.
        assertEquals(2 to 1, p.landOn)
    }

    @Test fun midSeasonWeeklyShowSaysWhenTheNextEpisodeAirs() {
        val show = Show(mapOf(1 to listOf("2026-11-06", "2026-11-13", "2026-11-20", "2026-11-27", "2026-12-04")))
        val p = plan(show, Position.After(1, 3))
        assertEquals("Rewatch S1 E1", p.label)
        assertEquals("Next episode Fri, Nov 27", p.note)
    }

    @Test fun nextYearShowsTheYear() {
        assertEquals("Thu, Jan 7, 2027", NextUp.friendly("2027-01-07", today))
    }

    @Test fun announcedButUndatedIsCaughtUp() {
        // TMDb lists the next episode with no date, and says the newest aired one is the one you finished.
        val show = Show(mapOf(1 to aired(4) + listOf("", "")), lastAired = AirMark(1, 4, "2025-04-14"))
        val p = plan(show, Position.After(1, 4))
        assertTrue(p.rewatch); assertEquals("You're caught up", p.note)
    }

    @Test fun returningShowWithNothingListedIsCaughtUp() {
        val p = plan(Show(mapOf(1 to aired(8))), Position.After(1, 8))
        assertEquals("You're caught up", p.note)
    }

    @Test fun nextSeasonOnlyKnownFromTheShowsNextAiring() {
        val show = Show(mapOf(1 to aired(8)), nextAiring = AirMark(2, 1, "2027-02-02"))
        val p = plan(show, Position.After(1, 8))
        assertEquals("Season 2 starts Tue, Feb 2, 2027", p.note)
    }

    @Test fun undatedEpisodeAlreadyAiredStillPlays() {
        // No date on TMDb but the show says it's out: still offered.
        val show = Show(mapOf(1 to aired(3) + listOf("")), lastAired = AirMark(1, 4, ""))
        assertEquals("Play S1 E4", plan(show, Position.After(1, 3)).label)
    }

    @Test fun inProgressEpisodeResumes() {
        val p = plan(Show(mapOf(1 to aired(8))), Position.Resume(1, 5))
        assertEquals("Resume S1 E5", p.label); assertNull(p.note)
    }

    @Test fun neverWatchedStartsAtTheBeginning() {
        val p = plan(Show(mapOf(0 to aired(2), 1 to aired(8))), Position.Start)
        assertEquals("Play S1 E1", p.label)
    }

    @Test fun notYetPremieredSaysWhen() {
        val p = plan(Show(mapOf(1 to listOf("2026-12-25"))), Position.Start)
        assertEquals("Play S1 E1", p.label); assertEquals("Premieres Fri, Dec 25", p.note)
    }

    @Test fun specialsNeverLeadIntoTheShow() = runBlocking {
        val show = Show(mapOf(0 to aired(3), 1 to aired(8)))
        assertEquals(2, NextUp.nextAired(show.details, show.load, 0, 1, today)?.number)
        assertEquals(0, NextUp.nextAired(show.details, show.load, 0, 1, today)?.season)
        assertNull(NextUp.nextAired(show.details, show.load, 0, 3, today))
        // And the last regular episode doesn't lead into the specials.
        assertNull(NextUp.nextAired(show.details, show.load, 1, 8, today))
    }

    @Test fun seasonWithNoEpisodesListedIsSkipped() {
        val p = plan(Show(mapOf(1 to aired(8), 2 to emptyList(), 3 to aired(4))), Position.After(1, 8))
        assertEquals("Play S3 E1", p.label)
    }

    @Test fun playerNextStopsAtUnairedEpisodes() = runBlocking {
        val show = Show(mapOf(1 to listOf("2026-11-13", "2026-11-20", "2026-11-27")))
        assertEquals(2, NextUp.nextAired(show.details, show.load, 1, 1, today)?.number)
        assertNull(NextUp.nextAired(show.details, show.load, 1, 2, today))
    }

    // ---- Where you are ----

    private fun entry(s: Int, e: Int, pct: Int, at: Long) = Prefs.ProgressEntry("e:1:$s:$e", pct * 10L, 1000L, at, "")

    @Test fun positionFromValFlixProgress() {
        assertEquals(Position.Resume(2, 3), NextUp.position(listOf(entry(2, 3, 40, 9), entry(2, 2, 100, 5)), emptySet(), 1))
        assertEquals(Position.After(2, 3), NextUp.position(listOf(entry(2, 3, 95, 9)), emptySet(), 1))
    }

    @Test fun rewatchingAnOldSeasonCarriesOnInIt() {
        // Finished S1 E3 in ValFlix just now, though the account has the whole show watched.
        assertEquals(Position.After(1, 3), NextUp.position(listOf(entry(1, 3, 100, 9)), setOf("5:8", "5:7"), 1))
    }

    @Test fun positionFromTheAccountWhenNothingPlayedHere() {
        assertEquals(Position.After(3, 2), NextUp.position(emptyList(), setOf("1:1", "3:2", "2:9", "0:4"), 1))
        assertEquals(Position.Start, NextUp.position(emptyList(), emptySet(), 1))
    }

    @Test fun providerPositionUsesOnlyTheService() {
        // In progress on the service, past the newest watched: resume it.
        assertEquals(Position.Resume(2, 4), NextUp.providerPosition(mapOf((2 to 4) to 40f), setOf("2:3", "1:8")))
        // A stale resume point before the newest watched one is ignored.
        assertEquals(Position.After(3, 1), NextUp.providerPosition(mapOf((1 to 2) to 50f), setOf("3:1")))
        // Nothing in progress: after the newest watched (specials don't count).
        assertEquals(Position.After(2, 9), NextUp.providerPosition(emptyMap(), setOf("2:9", "0:3")))
        assertEquals(Position.Start, NextUp.providerPosition(emptyMap(), emptySet()))
    }

    @Test fun aFinishedSpecialDoesntMoveYou() {
        assertEquals(Position.After(2, 4), NextUp.position(listOf(entry(0, 1, 100, 9), entry(2, 4, 100, 5)), emptySet(), 1))
        assertEquals(Position.After(3, 1), NextUp.position(listOf(entry(0, 1, 100, 9)), setOf("3:1"), 1))
    }

    /** WeTrakr: a show you're caught up on comes back when its next episode is out, not before. */
    @Test fun weTrakrCaughtUpShowComesBack() {
        fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val lastWeek = AirMark(1, 4, today.minusDays(8).toString())
        val yesterday = AirMark(1, 5, today.minusDays(1).toString())
        fun back(last: AirMark?, next: AirMark?, watched: Long) =
            com.adamsbuilds.valflix.accounts.WeTrakr.run { outSince(newestDay(last, next, today), watched) }
        // Out last night, last watched a week ago; also when TMDb still calls it the next one.
        assertTrue(back(yesterday, null, at(today.minusDays(7), 21)))
        assertTrue(back(lastWeek, yesterday, at(today.minusDays(7), 21)))
        // Still to come: not yet.
        assertFalse(back(lastWeek, AirMark(1, 5, today.plusDays(1).toString()), at(today.minusDays(7), 0)))
        // Last night's already watched.
        assertFalse(back(yesterday, null, at(today, 9)))
        // Watched one at noon, another came out that evening.
        assertTrue(back(yesterday, null, at(today.minusDays(1), 12)))
        assertFalse(back(null, null, 0L))
    }
}
