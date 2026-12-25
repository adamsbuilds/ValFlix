package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.debrid.CloudItem
import com.adamsbuilds.valflix.debrid.DebridService
import com.adamsbuilds.valflix.debrid.TempItems
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.Source
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** What ValFlix adds to a debrid to make a link comes off again; what's yours stays. */
@RunWith(RobolectricTestRunner::class)
class TempItemsTest {
    private val prefs = Prefs(RuntimeEnvironment.getApplication())

    private inner class Fake(override val id: String, var works: Boolean = true) : DebridService() {
        val removed = ArrayList<String>()
        override val name = "Made-up debrid"
        override val short = "XX"
        override val linked = true
        override fun unlink() {}
        override suspend fun status(): String? = null
        override suspend fun checkCached(hashes: List<String>, q: ScrapeQuery) = emptySet<String>()
        override suspend fun resolve(source: Source, q: ScrapeQuery): String? = null
        override suspend fun removeFromCloud(item: CloudItem): Boolean { delay(20); if (works) removed += item.id; return works }
        fun note(before: Set<String>?, item: String) = noteTemp(prefs, before, item, "A movie", "abc")
    }

    @Test fun addedForALinkComesOff() = runBlocking {
        val d = Fake("x1"); TempItems.using(d, "1"); d.note(setOf("9"), "1")
        assertTrue(TempItems.isOurs(prefs, "x1", "1"))
        TempItems.finish(prefs, d, "1")
        assertEquals(listOf("1"), d.removed); assertFalse(TempItems.isOurs(prefs, "x1", "1"))
    }

    @Test fun yoursStays() = runBlocking {
        val d = Fake("x2")
        TempItems.using(d, "1"); d.note(setOf("1"), "1"); TempItems.finish(prefs, d, "1")
        TempItems.using(d, "2"); d.note(null, "2"); TempItems.finish(prefs, d, "2")
        TempItems.using(d, "3"); d.note(emptySet(), "3"); TempItems.keep(prefs, "x2", "ABC"); TempItems.finish(prefs, d, "3")
        assertTrue(d.removed.isEmpty())
    }

    @Test fun aFailedRemovalIsRememberedAndNextTimeStillOurs() = runBlocking {
        val d = Fake("x3", works = false)
        TempItems.using(d, "1"); d.note(emptySet(), "1"); TempItems.finish(prefs, d, "1")
        assertEquals(setOf("1"), TempItems.ours(prefs, "x3"))
        // Played again: it's in the account now, but still known to be ValFlix's.
        d.works = true
        TempItems.using(d, "1"); d.note(setOf("1"), "1"); TempItems.finish(prefs, d, "1")
        assertEquals(listOf("1"), d.removed); assertTrue(TempItems.ours(prefs, "x3").isEmpty())
    }

    @Test fun leavingDoesntSkipIt() = runBlocking {
        val d = Fake("x4")
        val job = launch {
            TempItems.using(d, "1"); d.note(emptySet(), "1")
            try { delay(60_000) } finally { TempItems.finish(prefs, d, "1") }
        }
        delay(50); job.cancelAndJoin()
        assertEquals(listOf("1"), d.removed)
    }

    @Test fun notTakenFromUnderAnotherLink() = runBlocking {
        val d = Fake("x5")
        TempItems.using(d, "1"); d.note(emptySet(), "1"); TempItems.using(d, "1")
        TempItems.finish(prefs, d, "1"); assertTrue(d.removed.isEmpty())
        TempItems.finish(prefs, d, "1"); assertEquals(listOf("1"), d.removed)
    }
}
