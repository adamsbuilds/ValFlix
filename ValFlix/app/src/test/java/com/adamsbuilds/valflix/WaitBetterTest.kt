package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.debrid.CloudRef
import com.adamsbuilds.valflix.scrape.Release
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.SortPriority
import com.adamsbuilds.valflix.scrape.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Settings › Player › Wait for a better match. */
@RunWith(RobolectricTestRunner::class)
class WaitBetterTest {
    private val graph = AppGraph(RuntimeEnvironment.getApplication())
    private val prefs = graph.prefs
    private val engine = graph.sources
    private val q = ScrapeQuery(title = "Test Movie", year = 2026, imdbId = "tt0", isMovie = true)

    private fun src(name: String, cloud: Boolean = false, gb: Double = 10.0) = Source(
        hash = name, name = name, provider = "t", sizeGb = gb, seeders = 0, quality = Release.quality(name), tags = Release.tags(name),
        cachedOn = setOf("tb"), cloud = if (cloud) CloudRef("tb", "1", "1", name) else null,
    )

    private val mine1080 = src("Test.Movie.2026.1080p.WEB-DL.x265", cloud = true)
    private val mine4k = src("Test.Movie.2026.2160p.WEB-DL.HDR.x265", cloud = true)
    private val other4k = src("Test.Movie.2026.2160p.WEB-DL.HDR.DDP5.1.x265", gb = 20.0)
    private val imax4k = src("Test.Movie.2026.IMAX.2160p.WEB-DL.HDR.x265", gb = 15.0)

    @Test fun offPlaysYourOwnCopyAtOnce() {
        assertEquals(listOf(mine1080), engine.autoplayOrder(listOf(mine1080), q, searching = true))
        assertEquals(mine1080, engine.autoplayOrder(listOf(mine1080, other4k), q).first())
    }

    @Test fun onHoldsALesserCopyAndPlaysTheBetterOne() {
        prefs.autoplayWaitBetter = true
        assertTrue(engine.autoplayOrder(listOf(mine1080), q, searching = true).isEmpty())
        assertEquals(listOf(other4k, mine1080), engine.autoplayOrder(listOf(mine1080, other4k), q))
    }

    @Test fun onPlaysOneThatsJustRightAtOnceAndYoursWinsATie() {
        prefs.autoplayWaitBetter = true
        assertEquals(listOf(mine4k), engine.autoplayOrder(listOf(mine4k), q, searching = true))
        assertEquals(mine4k, engine.autoplayOrder(listOf(other4k, mine4k), q).first())
        // Nothing better turned up: yours still plays.
        assertEquals(listOf(mine1080), engine.autoplayOrder(listOf(mine1080), q))
    }

    @Test fun imaxAndTheQualityLimitCount() {
        prefs.autoplayWaitBetter = true
        prefs.preferImax = true
        assertTrue(engine.autoplayOrder(listOf(mine4k), q, searching = true).isEmpty())
        assertEquals(imax4k, engine.autoplayOrder(listOf(mine4k, other4k, imax4k), q).first())
        prefs.preferImax = false
        prefs.autoplayMaxQuality = "1080p"
        assertEquals(listOf(mine1080), engine.autoplayOrder(listOf(mine1080), q, searching = true))
        assertEquals(listOf(mine1080), engine.autoplayOrder(listOf(mine1080, other4k), q))
    }

    @Test fun bestAllowedGoesByWhatsShown() {
        assertEquals("4K", SortPriority.bestAllowed("") { true })
        assertEquals("1080p", SortPriority.bestAllowed("") { it != "4K" })
        assertEquals("720p", SortPriority.bestAllowed("720p") { true })
    }
}
