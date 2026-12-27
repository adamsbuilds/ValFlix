package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.debrid.CloudFile
import com.adamsbuilds.valflix.debrid.CloudItem
import com.adamsbuilds.valflix.debrid.CloudNames
import com.adamsbuilds.valflix.debrid.DebridCloud
import com.adamsbuilds.valflix.debrid.DebridService
import com.adamsbuilds.valflix.debrid.FilePick
import com.adamsbuilds.valflix.debrid.TorrentFiles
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

    /** The size shown for a pack is the episode that plays, exactly, with the whole pack's beside it. */
    @Test fun anEpisodesOwnSizeAndItsPacks() {
        val q = ScrapeQuery("tt1", isMovie = false, season = 1, episode = 2, title = "Berserk", year = 1997)
        val files = listOf(CloudFile("1", "P/Berserk - 01x01 - A.mkv", 5_000), CloudFile("2", "P/Berserk - 01x02 - B.mkv", 6_123), CloudFile("3", "P/art.jpg", 7))
        assertEquals(Triple(6_123L, 11_130L, 2), FilePick.packSizes(files, q))
        // Not in it: nothing made up. The only video: no pack size.
        assertNull(FilePick.packSizes(files, q.copy(episode = 9)))
        assertEquals(Triple(6_123L, 0L, 0), FilePick.packSizes(files.drop(1), q))
        // One episode with a short clip beside it isn't a pack.
        val clip = CloudFile("4", "P/Berserk - Opening.mkv", 300)
        assertEquals(Triple(6_123L, 0L, 0), FilePick.packSizes(files.drop(1) + clip, q))
    }

    /** A pack over the limit by its own size: the episode's decides when it's about to play, on any service. */
    @Test fun aPacksEpisodeIsCheckedAgainstTheLimit() {
        val gb = 1_073_741_824L
        val q = ScrapeQuery("tt1", isMovie = false, season = 1, episode = 2, title = "Berserk", year = 1997)
        val files = listOf(CloudFile("1", "P/Berserk - 01x01.mkv", 2 * gb), CloudFile("2", "P/Berserk - 01x02.mkv", 6 * gb))
        val pack = Source("c".repeat(40), "Berserk S01 1080p", "Test", 50.0, 0, "1080p", emptyList(), pack = "season")
        assertTrue(pack.sizeUnsure)
        assertFalse(pack.copy(pack = "").sizeUnsure)
        fun pick(max: Double, e: Int) = FilePick.run { forget(); pick(files, { it.path }, { it.bytes }, q.copy(episode = e), pack.copy(maxGb = max)) }
        assertEquals("1", pick(5.0, 1)?.id); assertFalse(FilePick.overLimit)
        assertNull(pick(5.0, 2)); assertTrue(FilePick.overLimit)
        assertEquals("2", pick(0.0, 2)?.id)
        // Remembered with exact sizes for the source list.
        assertEquals(Triple(6 * gb, 8 * gb, 2), FilePick.packSizes(TorrentFiles.get(pack.hash)!!, q))
    }

    /** Add packs to cloud goes by what's in the torrent, not only by its name, and never takes a movie collection. */
    @Test fun aPackNamedAfterOneEpisodeIsStillAPack() {
        val q = ScrapeQuery("tt1", isMovie = false, season = 1, episode = 2, title = "Berserk", year = 1997)
        val one = Source("d".repeat(40), "Berserk - 01x02.mkv", "Test", 2.0, 0, "1080p", emptyList())
        assertFalse(DebridCloud.isPack(one, q))
        assertTrue(DebridCloud.isPack(one.copy(packVideos = 25), q))
        assertTrue(DebridCloud.isPack(one.copy(pack = "season"), q))
        assertFalse(DebridCloud.isPack(one.copy(packVideos = 3), ScrapeQuery("tt2", isMovie = true, title = "Film", year = 2000)))
        // Its files only known once a link was made (Real-Debrid, AllDebrid).
        TorrentFiles.put(one.hash, listOf(CloudFile("1", "P/Berserk - 01x01.mkv", 2_000), CloudFile("2", "P/Berserk - 01x02.mkv", 2_100)))
        assertTrue(DebridCloud.isPack(one, q))
    }

    /** A "season" torrent holding only episode 1 played as episode 11. */
    @Test fun aLoneFileOfAnotherEpisodeIsntPlayed() {
        val q = ScrapeQuery("tt1", isMovie = false, season = 1, episode = 11, title = "Marshals", year = 2026)
        val first = listOf(CloudFile("1", "Marshals.S01.1080p/Marshals.S01E01.1080p.mkv", 3_000))
        fun pick(files: List<CloudFile>, q: ScrapeQuery) = FilePick.choose(files, { it.path }, { it.bytes }, q)
        assertNull(pick(first, q))
        assertEquals("1", pick(first, q.copy(episode = 1))?.id)
        // Its name doesn't say an episode: still taken, as before. Anime too, whatever number it has.
        assertEquals("1", pick(listOf(CloudFile("1", "x/video.mkv", 3_000)), q)?.id)
        assertEquals("1", pick(first, q.copy(isAnime = true))?.id)

        val s = Source("e".repeat(40), "Marshals.S01.1080p", "Test", 3.0, 0, "1080p", emptyList(), pack = "season")
        assertFalse("its files aren't known", FilePick.lacks(s, q))
        assertTrue(DebridCloud.isPack(s, q))
        TorrentFiles.put(s.hash, first)
        assertTrue(FilePick.lacks(s, q))
        assertFalse(FilePick.lacks(s, q.copy(episode = 1)))
        // One episode isn't a pack, whatever it's called.
        assertFalse(DebridCloud.isPack(s, q.copy(episode = 1)))
    }
}
