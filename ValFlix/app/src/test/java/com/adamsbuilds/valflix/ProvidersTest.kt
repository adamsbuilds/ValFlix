package com.adamsbuilds.valflix

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.adamsbuilds.valflix.accounts.LocalTracker
import com.adamsbuilds.valflix.accounts.MdbListAccount
import com.adamsbuilds.valflix.accounts.WatchEvent
import com.adamsbuilds.valflix.accounts.WatchProviders
import com.adamsbuilds.valflix.accounts.WatchTracker
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The watch provider rules: defaults, auto-pick, asking, falling back, and where watched changes go. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ProvidersTest {
    private class Fake(override val id: String, var on: Boolean = false) : WatchTracker {
        override val name = id
        override val linked get() = on
        val marked = mutableListOf<String>()
        override suspend fun markWatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean { marked += "w$tmdbId"; return true }
        override suspend fun markUnwatched(type: MediaType, tmdbId: Int, season: Int?, episode: Int?): Boolean { marked += "u$tmdbId"; return true }
        override suspend fun clearPlayback(type: MediaType, tmdbId: Int, season: Int?, episode: Int?) { marked += "c$tmdbId" }
        override suspend fun scrobble(event: WatchEvent): Boolean { marked += "s${event.tmdbId}"; return true }
        var movies: Set<Int> = emptySet()
        var paused: Map<String, Float> = emptyMap()
        var episodes: Set<String> = emptySet()
        override suspend fun watchedMovieIds(): Set<Int> = movies
        override suspend fun playbackProgress(): Map<String, Float> = paused
        override suspend fun showWatchedEpisodes(tmdbId: Int, imdbId: String?): Set<String> = episodes
    }

    private lateinit var prefs: Prefs
    private lateinit var trakt: Fake
    private lateinit var simkl: Fake
    private lateinit var mdblist: Fake
    private lateinit var punchplay: Fake
    private lateinit var p: WatchProviders

    @Before fun setUp() {
        prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.remove(WatchProviders.KEY)
        trakt = Fake("trakt"); simkl = Fake("simkl"); mdblist = Fake("mdblist"); punchplay = Fake("punchplay")
        p = WatchProviders(prefs, listOf(trakt, simkl, mdblist, punchplay), LocalTracker(prefs, Tmdb(prefs)))
    }

    @Test fun newInstallStartsOnValFlix() {
        assertEquals("local", p.selectedId)
        assertEquals("local", p.current.id)
        assertEquals(listOf("local"), p.choices().map { it.id })
    }

    @Test fun existingTraktInstallKeepsTrakt() {
        trakt.on = true; mdblist.on = true
        assertEquals("trakt", p.selectedId)
        // Saved on first read, so it doesn't change later by itself.
        trakt.on = false
        assertEquals("trakt", prefs.str(WatchProviders.KEY))
        assertEquals("ValFlix falls in while Trakt isn't linked", "local", p.current.id)
    }

    @Test fun existingMdbListOnlyInstallStaysOnValFlix() {
        mdblist.on = true
        assertEquals("local", p.selectedId)
    }

    @Test fun theOnlyLinkedServiceIsPickedAutomatically() {
        assertEquals("local", p.selectedId)
        simkl.on = true
        assertFalse("nothing to ask", p.afterLink("simkl"))
        assertEquals("simkl", p.current.id)
    }

    @Test fun aSecondServiceAsksFirst() {
        trakt.on = true
        p.afterLink("trakt")
        punchplay.on = true
        assertTrue("asks before switching", p.afterLink("punchplay"))
        assertEquals("still Trakt until the user says yes", "trakt", p.current.id)
        p.select("punchplay")
        assertEquals("punchplay", p.current.id)
        assertEquals(listOf("local", "trakt", "punchplay"), p.choices().map { it.id })
    }

    @Test fun unlinkingTheProviderHandsOver() {
        trakt.on = true; p.afterLink("trakt")
        mdblist.on = true; p.afterLink("mdblist")
        trakt.on = false; p.afterUnlink("trakt")
        assertEquals("mdblist", p.current.id)
        mdblist.on = false; p.afterUnlink("mdblist")
        assertEquals("local", p.current.id)
    }

    @Test fun unlinkingAnotherServiceLeavesTheProviderAlone() {
        trakt.on = true; p.afterLink("trakt")
        simkl.on = true; p.afterLink("simkl")
        simkl.on = false; p.afterUnlink("simkl")
        assertEquals("trakt", p.current.id)
    }

    @Test fun watchedChangesGoToTheProviderOnly() = runBlocking {
        trakt.on = true; p.afterLink("trakt")
        simkl.on = true; mdblist.on = true
        p.markWatched(MediaType.MOVIE, 7)
        p.markUnwatched(MediaType.MOVIE, 3)
        p.scrobble(WatchEvent(MediaType.MOVIE, 8, null, null, 100.0))
        assertEquals(listOf("w7", "u3", "s8"), trakt.marked)
        assertTrue("other linked accounts get nothing", simkl.marked.isEmpty() && mdblist.marked.isEmpty())
    }

    /** Rewatching: a paused spot on something watched before still offers resume, and it stays watched. */
    @Test fun pausedRewatchKeepsItsSpot() = runBlocking {
        trakt.on = true; p.afterLink("trakt")
        trakt.movies = setOf(11, 12)
        trakt.episodes = setOf("1:3", "1:4")
        trakt.paused = mapOf("m:11" to 40f, "e:82591:1:4" to 76f)
        val w = com.adamsbuilds.valflix.accounts.WatchState(prefs, p, com.adamsbuilds.valflix.tmdb.Tmdb(prefs))
        w.refresh(force = true)
        w.loadShow(82591, "tt8690728", force = true)
        val ep = w.episode(82591, 1, 4)
        assertTrue(ep.watched); assertEquals(0.76f, ep.progress!!, 0.001f)
        val mv = w.movie(11)
        assertTrue(mv.watched); assertEquals(0.40f, mv.progress!!, 0.001f)
        assertEquals(com.adamsbuilds.valflix.accounts.WatchMark(true, null), w.movie(12))
        assertEquals(com.adamsbuilds.valflix.accounts.WatchMark(true, null), w.episode(82591, 1, 3))
    }

    @Test fun underOnePercentIsNotSent() = runBlocking {
        trakt.on = true; p.afterLink("trakt")
        p.scrobble(WatchEvent(MediaType.MOVIE, 9, null, null, 0.6))
        p.scrobble(WatchEvent(MediaType.MOVIE, 10, null, null, 1.0))
        assertEquals(listOf("s10"), trakt.marked)
    }

    @Test fun onValFlixLinkedServicesGetNothing() = runBlocking {
        mdblist.on = true   // linked before, never picked: provider stays ValFlix
        assertEquals("local", p.current.id)
        p.scrobble(WatchEvent(MediaType.TV, 5, 1, 2, 100.0))
        assertTrue(mdblist.marked.isEmpty())
    }

    @Test fun onlyValFlixShowsItsOwnSavedProgress() {
        assertTrue(p.showsLocalProgress)
        trakt.on = true; p.afterLink("trakt")
        assertFalse("a service as provider shows only its own progress", p.showsLocalProgress)
        p.select("local")
        assertTrue(p.showsLocalProgress)
    }

    @Test fun ratingLabels() {
        assertEquals("IMDb" to "7.8", MdbListAccount.ratingLabel("imdb", 7.8))
        assertEquals("RT" to "92%", MdbListAccount.ratingLabel("tomatoes", 92.0))
        assertEquals("Metacritic" to "74", MdbListAccount.ratingLabel("metacritic", 74.0))
        assertEquals(null, MdbListAccount.ratingLabel("unknownsite", 5.0))
    }
}
