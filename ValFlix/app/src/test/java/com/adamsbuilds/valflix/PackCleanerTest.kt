package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.debrid.PackCleaner
import com.adamsbuilds.valflix.debrid.PackCleaner.Ep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
class PackCleanerTest {
    private fun holds(name: String, vararg files: String): Set<String> = kotlinx.coroutines.runBlocking {
        val prefs = com.adamsbuilds.valflix.core.Prefs(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        com.adamsbuilds.valflix.debrid.DebridCloud(prefs, emptyList()).episodesIn(
            com.adamsbuilds.valflix.debrid.CloudItem("tb", "1", name, 0L, files.map { com.adamsbuilds.valflix.debrid.CloudFile("", it, 1L) }))
    }

    @Test
    fun whatAPackHolds() {
        assertEquals(
            setOf("1:1", "1:2"),
            holds("Miami.Vice.S01.1080p.BluRay.x264-ROVERS", "Miami.Vice.S01/miami.vice.s01e01.1080p.mkv", "Miami.Vice.S01/miami.vice.s01e02.1080p.mkv",
                "Miami.Vice.S01/Sample/sample-miami.vice.s01e02.mkv", "Miami.Vice.S01/Extras/Making of.mkv", "Miami.Vice.S01/info.nfo"),
        )
        // A video with no number in it: not sure, so it stays.
        assertTrue("?" in holds("Show.S01.1080p", "Show.S01/show.s01e01.mkv", "Show.S01/Making of.mkv"))
        assertEquals(setOf("1:*"), holds("Show.S01.1080p.WEB"))
    }

    private val one = mapOf(1 to listOf(Ep(1, 1, true), Ep(1, 2, true), Ep(1, 3, true)))
    private val pack = setOf("1:1", "1:2", "1:3")
    private fun done(
        holds: Set<String> = pack, seasons: Map<Int, List<Ep>> = one, watched: Set<String> = pack,
        before: Set<String>? = setOf("1:1"), playedAt: (String) -> Long = { 0L },
    ) = PackCleaner.finished(holds, seasons, watched, before, 100L, playedAt)

    @Test
    fun allWatchedIsFinished() {
        assertTrue(done())
        assertTrue(done(holds = setOf("1:*")))
        assertTrue(done(holds = pack + "0:1"))
        assertFalse(done(watched = setOf("1:1", "1:2")))
    }

    @Test
    fun aSeasonStillGoingStays() {
        val going = mapOf(1 to one.getValue(1) + Ep(1, 4, false))
        assertFalse(done(seasons = going))
        // Out, but not in the pack and not watched yet.
        assertFalse(done(seasons = mapOf(1 to one.getValue(1) + Ep(1, 4, true))))
    }

    @Test
    fun everySeasonInItCounts() {
        val two = one + (2 to listOf(Ep(2, 1, true)))
        assertFalse(done(holds = pack + "2:1", seasons = two))
        assertTrue(done(holds = pack + "2:1", seasons = two, watched = pack + "2:1"))
    }

    @Test
    fun watchingItAgainWaitsForTheEnd() {
        assertFalse(done(before = pack))
        assertFalse(done(before = pack, playedAt = { if (it == "1:1") 200L else 50L }))
        assertTrue(done(before = pack, playedAt = { if (it == "1:3") 200L else 0L }))
        // Not known what was watched before: only once its end was watched here.
        assertFalse(done(before = null))
        assertTrue(done(before = null, playedAt = { 200L }))
    }

    @Test
    fun staysWhenItIsntSure() {
        assertFalse(done(holds = emptySet()))
        assertFalse(done(holds = setOf("?")))
        assertFalse(done(holds = pack + "?"))
        assertFalse(done(holds = setOf("*")))
        assertFalse(done(holds = pack + "1:24"))
        assertFalse(done(seasons = emptyMap()))
        assertFalse(done(seasons = mapOf(1 to emptyList())))
    }
}
