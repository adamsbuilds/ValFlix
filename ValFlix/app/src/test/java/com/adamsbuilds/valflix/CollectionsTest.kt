package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.Collections
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Torrents that hold several movies: told apart from single ones, and the right movie found in them. */
class CollectionsTest {
    private fun movie(title: String, year: Int, vararg aliases: String) =
        ScrapeQuery("tt1", isMovie = true, title = title, year = year, aliases = aliases.toList())
    private val gb = 1_073_741_824.0
    private fun pick(q: ScrapeQuery, vararg files: Pair<String, Double>, named: String? = null, collection: Boolean = false) =
        Collections.pick(files.toList(), { it.first }, { (it.second * gb).toLong() }, q, named, collection)?.first?.substringAfterLast('/')

    private val avengers = movie("The Avengers", 2012)
    private val pack = "The.Avengers.Collection.2012-2019.1080p.BluRay"
    private val four = arrayOf(
        "$pack/The.Avengers.2012.1080p.BluRay.mkv" to 9.1, "$pack/Avengers.Age.of.Ultron.2015.1080p.BluRay.mkv" to 9.0,
        "$pack/Avengers.Infinity.War.2018.1080p.BluRay.mkv" to 10.2, "$pack/Avengers.Endgame.2019.1080p.BluRay.mkv" to 12.26,
    )

    @Test fun theMovieAskedForNotTheBiggest() {
        assertEquals("The.Avengers.2012.1080p.BluRay.mkv", pick(avengers, *four))
        assertEquals("The.Avengers.2012.1080p.BluRay.mkv", pick(avengers, *four, named = "The.Avengers.2012.1080p.BluRay.mkv", collection = true))
        assertEquals("Avengers.Endgame.2019.1080p.BluRay.mkv", pick(movie("Avengers: Endgame", 2019), *four))
        assertEquals("Avengers.Infinity.War.2018.1080p.BluRay.mkv", pick(movie("Avengers: Infinity War", 2018), *four))
    }

    @Test fun anotherMovieNeverPlaysInItsPlace() {
        assertNull(pick(avengers, *four.drop(1).toTypedArray()))
        assertNull(pick(avengers, "Avengers Endgame.mkv" to 12.0, "Avengers Infinity War.mkv" to 10.0, collection = true))
        assertNull(pick(movie("Iron Man", 2008), "Iron.Man.Trilogy/Iron Man 2.mkv" to 9.0, "Iron.Man.Trilogy/Iron Man 3.mkv" to 10.0))
    }

    @Test fun sequelsWithoutYears() {
        val f = arrayOf("Iron Man Trilogy/1. Iron Man.mkv" to 8.0, "Iron Man Trilogy/2. Iron Man 2.mkv" to 9.0, "Iron Man Trilogy/3. Iron Man 3.mkv" to 10.0)
        assertEquals("1. Iron Man.mkv", pick(movie("Iron Man", 2008), *f))
        assertEquals("2. Iron Man 2.mkv", pick(movie("Iron Man 2", 2010), *f))
    }

    @Test fun translatedNamesGoByYear() {
        assertEquals("Mstiteli.2012.mkv", pick(avengers, "Mstiteli.2012.mkv" to 9.0, "Mstiteli.Final.2019.mkv" to 12.0))
    }

    @Test fun foldersNameTheMovieWhenFilesDont() {
        assertEquals("a.mkv", pick(avengers, "Marvel Collection/The Avengers (2012)/a.mkv" to 9.0, "Marvel Collection/Avengers Endgame (2019)/b.mkv" to 12.0))
    }

    @Test fun singleMoviesPlayAsBefore() {
        // A disc: the longest stream. Bonus material: never over the movie. Two cuts: the larger. No names at all: the largest.
        assertEquals("00801.m2ts", pick(avengers, "The Avengers 2012 COMPLETE BLURAY/BDMV/STREAM/00800.m2ts" to 1.0, "The Avengers 2012 COMPLETE BLURAY/BDMV/STREAM/00801.m2ts" to 30.0))
        assertEquals("Avengers.mkv", pick(avengers, "Avengers.mkv" to 10.0, "Avengers 2012 deleted scenes.mkv" to 0.3))
        assertEquals("b.mkv", pick(avengers, "a.mkv" to 3.0, "b.mkv" to 4.0))
        assertEquals("The.Avengers.2012.Extended.mkv", pick(avengers, "The.Avengers.2012.mkv" to 9.0, "The.Avengers.2012.Extended.mkv" to 9.5))
        assertEquals("x.mkv", pick(avengers, "x.mkv" to 9.0))
        assertEquals("Blade.Runner.2049.2017.mkv", pick(movie("Blade Runner 2049", 2017), "Blade.Runner.2049.2017.mkv" to 9.0, "Blade.Runner.1982.mkv" to 12.0))
        assertEquals("Dune.Part.One.2021.mkv", pick(movie("Dune", 2021), "Dune.Part.One.2021.mkv" to 9.0, "Dune.Part.Two.2024.mkv" to 12.0))
        // A service that gives no sizes.
        assertEquals("The.Avengers.2012.mkv", pick(avengers, "Avengers.Endgame.2019.mkv" to 0.0, "The.Avengers.2012.mkv" to 0.0))
    }

    @Test fun collectionsAreToldFromSingles() {
        listOf(pack, "The Avengers Quadrilogy 1080p", "Marvel 4 Movies The Avengers", "Avengers 2012-2019 BluRay").forEach { assertTrue(it, Collections.isCollection(it, avengers)) }
        listOf(
            "The.Avengers.2012.1080p.BluRay.x264", "The.Avengers.2012.COMPLETE.UHD.BLURAY", "The Avengers 2012 Criterion Collection 1080p", "The.Avengers.2012.Collectors.Edition",
        ).forEach { assertFalse(it, Collections.isCollection(it, avengers)) }
        assertFalse(Collections.isCollection("The.Twilight.Saga.New.Moon.2009.1080p", movie("The Twilight Saga: New Moon", 2009)))
        assertFalse(Collections.isCollection("The.Office.Collection", ScrapeQuery("tt2", isMovie = false, season = 1, episode = 1, title = "The Office")))
    }
}
