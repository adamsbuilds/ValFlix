package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.accounts.EarlyAir.MazeEpisode
import com.adamsbuilds.valflix.accounts.EpisodePictures
import com.adamsbuilds.valflix.tmdb.Episode
import org.junit.Assert.assertEquals
import org.junit.Test

class EpisodePicturesTest {
    private fun ours(n: Int, name: String, date: String) = Fake.episodes[0].copy(season = 2, number = n, name = name, airDate = date, stillPath = null)
    private fun theirs(n: Int, name: String, date: String, picture: String) = MazeEpisode(2, n, name, date, null, picture)

    @Test fun theSameEpisodeOnly() {
        val got = EpisodePictures.match(
            listOf<Episode>(ours(1, "The Sad Guinea Pig", "2027-01-01"), ours(2, "El último paseo", "2027-01-01"), ours(3, "Run", "2027-01-08"), ours(4, "Mating", "2027-01-01"), ours(5, "Cidiots", "2027-01-01")),
            listOf(theirs(1, "The Sad Guinea Pig", "2026-12-20", "https://x/1.jpg"), theirs(2, "The Last Walk", "2027-01-01", "https://x/2.jpg"),
                theirs(3, "Something else", "2026-11-01", "https://x/3.jpg"), theirs(4, "Mating", "2027-01-01", "")),
        )
        assertEquals(mapOf((2 to 1) to "https://x/1.jpg", (2 to 2) to "https://x/2.jpg"), got)
    }
}
