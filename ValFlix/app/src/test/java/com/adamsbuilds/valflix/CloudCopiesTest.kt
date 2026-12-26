package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.debrid.CloudFile
import com.adamsbuilds.valflix.debrid.CloudItem
import com.adamsbuilds.valflix.debrid.CloudNames
import com.adamsbuilds.valflix.debrid.DebridCloud
import com.adamsbuilds.valflix.debrid.DebridService
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.Source
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Several copies of a title in a cloud whose own list is behind (TorBox): added, removed one at a time. */
@RunWith(RobolectricTestRunner::class)
class CloudCopiesTest {
    private val prefs = Prefs(RuntimeEnvironment.getApplication())
    private val hashB = "b".repeat(40)
    private val a = CloudItem("tb", "t:1", "Berserk 1997 [1080p] S01", 48L shl 30, listOf(CloudFile("1", "x/Berserk - 01x02.mkv", 1), CloudFile("2", "x/art.jpg", 1)), "a".repeat(40))
    private val b = CloudItem("tb", "t:2", "Berserk", 50L shl 30, listOf(CloudFile("1", "Berserk/S01E02.mkv", 1)), hashB)

    /** [listed] is what its list says, whatever was really removed. */
    private inner class Fake(var listed: List<CloudItem>?) : DebridService() {
        val removed = ArrayList<String>()
        var refuse = false
        var reads = 0
        var later: Pair<Int, List<CloudItem>>? = null
        override val id = "tb"
        override val name = "Made-up debrid"
        override val short = "XX"
        override val linked = true
        override val hasCloud: Boolean get() = true
        override fun unlink() {}
        override suspend fun status(): String? = null
        override suspend fun checkCached(hashes: List<String>, q: ScrapeQuery) = emptySet<String>()
        override suspend fun resolve(source: Source, q: ScrapeQuery): String? = null
        override suspend fun cloudList(): List<CloudItem>? { reads++; return later?.takeIf { reads >= it.first }?.second ?: listed }
        override suspend fun keepInCloud(source: Source) = true
        override suspend fun removeFromCloud(item: CloudItem): Boolean { if (!refuse) removed += item.id; return !refuse }
    }

    @Test fun oneRemovedIsGoneThoughTheListStillHasIt() = runBlocking {
        val d = Fake(listOf(a, b)); val cloud = DebridCloud(prefs, listOf(d))
        assertEquals(2, cloud.items(d).size)
        assertTrue(cloud.remove(d, listOf(a)))
        assertEquals(listOf("t:1"), d.removed)
        assertEquals(listOf(b), cloud.items(d))
        cloud.invalidate("tb")
        assertEquals(listOf(b), cloud.items(d))
    }

    @Test fun refusedBecauseItsAlreadyGoneCountsAsRemoved() = runBlocking {
        val d = Fake(listOf(b)); val cloud = DebridCloud(prefs, listOf(d))
        d.refuse = true
        assertTrue(cloud.remove(d, listOf(a)))
        assertFalse(cloud.remove(d, listOf(b)))
        // Its list couldn't be read: not taken as gone.
        d.listed = null
        assertFalse(cloud.remove(d, listOf(a.copy(id = "t:9"))))
    }

    @Test fun somethingAddedIsLookedForUntilItsListed() = runBlocking {
        val d = Fake(listOf(a)); val cloud = DebridCloud(prefs, listOf(d))
        d.later = 3 to listOf(a, b)
        assertTrue(cloud.keep(d, Source(hashB, "S01E02 - Band of the Hawk.mkv", "Test", 2.0, 0, "1080p", emptyList(), cachedOn = setOf("tb"))))
        delay(3000)
        assertEquals(listOf(a, b), cloud.items(d))
        assertEquals(3, d.reads)
    }

    @Test fun copiesAreToldApart() {
        assertEquals("1 video · 48.0 GB", a.summary)
        assertEquals("", CloudItem("tb", "t:3", "x", 0).summary)
    }

    @Test fun episodeNumbersWithoutASeason() {
        assertEquals(null to 2, CloudNames.looseEpisode("Berserk Dual Audio Complete BD/Berkserk ep 02.mkv"))
        assertEquals(null to 7, CloudNames.looseEpisode("[Group] Show - 07 [1080p].mkv"))
        assertEquals(2 to 3, CloudNames.looseEpisode("Show/Season 2/Episode 03.mkv"))
        assertNull(CloudNames.looseEpisode("Berserk/S01E02 - Band of the Hawk.mkv"))
        assertNull(CloudNames.looseEpisode("Movie.2019.1080p.x264.mkv"))
    }
}
