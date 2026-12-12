package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.accounts.airedCount
import com.adamsbuilds.valflix.player.scrapeQueryFor
import com.adamsbuilds.valflix.tmdb.Details
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import org.junit.Assert.assertEquals
import org.junit.Test

/** Show check marks (episodes aired so far) and searching titles that have no IMDb id. */
class RowsTest {
    @Test fun airedSoFar() {
        val seasons = listOf(0 to 3, 1 to 10, 2 to 8, 3 to 10)
        // Season 3 is part-way through: seasons 1-2 in full, plus 4 episodes.
        assertEquals(22, airedCount(seasons, 3, 4))
        // Finished show: everything except specials.
        assertEquals(28, airedCount(seasons, null, null))
        assertEquals(18, airedCount(seasons, 2, 8))
    }

    @Test fun noImdbIdSearchesByName() {
        val d = Details(
            item = MediaItem(MediaType.TV, 999_001, "The Tupac Tapes", year = "2026"), imdbId = null, runtime = 0, genres = emptyList(),
            logoPath = null, tagline = "", certification = "", trailerKey = null, seasons = emptyList(),
            cast = emptyList(), recommendations = emptyList(), status = "Returning Series",
        )
        val q = scrapeQueryFor(d, null)
        assertEquals("", q.imdbId)
        assertEquals("The Tupac Tapes", q.title)
        assertEquals(2026, q.year)
        assertEquals("tt1234567", scrapeQueryFor(d, null, "tt1234567").imdbId)
    }
}
