package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.Extras
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ExtrasTest {
    private fun trailer(name: String, title: String, gb: Double = 2.0, movie: Boolean = true) =
        Extras.trailerReason(name, listOf(title), gb, movie)

    @Test fun showsWithTheWordInTheirTitleAreKept() {
        assertNull(trailer("Trailer.Park.Boys.S03E02.1080p.WEB.h264", "Trailer Park Boys", 0.8, movie = false))
        assertNull(trailer("Extras.S01E01.720p.BluRay.x264", "Extras", 0.6, movie = false))
        assertNull(trailer("The.Sample.2023.1080p.WEB-DL", "The Sample"))
    }

    @Test fun trailersAreCaught() {
        assertNotNull(trailer("Dune.Part.Two.2024.Official.Trailer.2160p", "Dune: Part Two", 0.3))
        assertNotNull(trailer("Oppenheimer 2023 Teaser 1080p", "Oppenheimer", 0.2))
        assertNotNull(trailer("Gladiator.II.2024.Featurette.1080p.WEB", "Gladiator II", 0.4))
        assertNotNull(trailer("Trailer.Park.Boys.S03E02.Sneak.Peek.1080p", "Trailer Park Boys", 0.2, movie = false))
    }

    @Test fun wordsOnlyCountWhole() {
        assertNull(trailer("Mission.Impossible.Promotion.Edition.1080p", "Mission: Impossible"))
    }

    @Test fun tinyMoviesAreCaughtBySize() {
        assertNotNull(trailer("Some.Movie.2024.1080p.WEB", "Some Movie", 0.05))
        assertNull(trailer("Some.Show.S01E01.720p", "Some Show", 0.2, movie = false))
    }
}
