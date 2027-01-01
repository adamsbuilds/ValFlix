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
        /** Titles this service doesn't know. */
        var unknown: Set<Int> = emptySet()
        override suspend fun scrobble(event: WatchEvent): Boolean { marked += "s${event.tmdbId}"; return event.tmdbId !in unknown }
        var movies: Set<Int> = emptySet()
        var paused: Map<String, Float> = emptyMap()
        var episodes: Set<String> = emptySet()
        var shows: Map<Int, Set<String>> = emptyMap()
        var showsRead = 0
        override val listsWatchedShows = true
        override suspend fun watchedShows(): Map<Int, Set<String>> { showsRead++; return shows }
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

    /** A season marked on the service's website after its page was opened here: its episodes get their marks too, not only the card. */
    @Test fun marksMadeElsewhereReachAPageThatWasOpen() = runBlocking {
        trakt.on = true; p.afterLink("trakt")
        trakt.shows = mapOf(5 to setOf("1:1"))
        val w = com.adamsbuilds.valflix.accounts.WatchState(prefs, p, com.adamsbuilds.valflix.tmdb.Tmdb(prefs))
        w.refresh(force = true)
        w.loadShow(243200, "tt1")
        assertFalse(w.episode(243200, 1, 1).watched)
        trakt.shows = trakt.shows + (243200 to setOf("1:1", "1:2")); trakt.episodes = setOf("1:1", "1:2")
        w.refresh(force = true)
        assertTrue(w.episode(243200, 1, 1).watched && w.episode(243200, 1, 2).watched)
        // Taken away there: gone the next time the page opens.
        trakt.shows = mapOf(5 to setOf("1:1")); trakt.episodes = emptySet()
        w.refresh(force = true); w.loadShow(243200, "tt1")
        assertFalse(w.episode(243200, 1, 1).watched)
    }

    /** All of season 1 watched and TMDb still counts only that, but season 2 is in Next Episode: no check mark. */
    @Test fun noCheckMarkWithAnEpisodeWaiting() = runBlocking {
        trakt.on = true; p.afterLink("trakt")
        trakt.shows = mapOf(5 to setOf("1:1", "1:2"), 6 to setOf("1:1"))
        val w = com.adamsbuilds.valflix.accounts.WatchState(prefs, p, com.adamsbuilds.valflix.tmdb.Tmdb(prefs))
        w.refresh(force = true)
        @Suppress("UNCHECKED_CAST")
        val aired = w.javaClass.getDeclaredField("aired").also { it.isAccessible = true }.get(w) as MutableMap<Int, Int>
        aired[5] = 2; aired[6] = 1
        assertTrue(w.show(5).watched && w.show(6).watched)
        fun next(e: Int, progress: Float? = null) = com.adamsbuilds.valflix.accounts.RowEntry(MediaType.TV, 5, 2, e, progress)
        w.nextEpisodes(listOf(next(1)))
        assertFalse(w.show(5).watched); assertTrue(w.show(6).watched)
        // A rewatch: the next episode is one you've seen.
        w.nextEpisodes(listOf(com.adamsbuilds.valflix.accounts.RowEntry(MediaType.TV, 5, 1, 2)))
        assertTrue(w.show(5).watched)
    }

    /** Recently Watched has something the check marks don't: they're read again at once, and once only. */
    @Test fun recentlyWatchedBringsTheCheckMarksUpToDate() = runBlocking {
        fun ep(show: Int, s: Int, e: Int) = com.adamsbuilds.valflix.accounts.RowEntry(MediaType.TV, show, s, e)
        trakt.on = true; p.afterLink("trakt")
        trakt.shows = mapOf(5 to setOf("1:1"))
        val w = com.adamsbuilds.valflix.accounts.WatchState(prefs, p, com.adamsbuilds.valflix.tmdb.Tmdb(prefs))
        w.recentlyWatched(listOf(ep(7, 1, 1)))
        assertEquals("nothing read yet: the first load is on its way", 0, trakt.showsRead)
        w.refresh(force = true)
        w.recentlyWatched(listOf(ep(5, 1, 1), ep(5, 0, 1)))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("all known (specials don't count)", 1, trakt.showsRead)
        trakt.shows = trakt.shows + (7 to setOf("1:1"))
        repeat(3) { w.recentlyWatched(listOf(ep(7, 1, 1), ep(5, 1, 1))); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle() }
        assertEquals(2, trakt.showsRead)
        assertTrue(w.hasWatchedEpisodes(7))
        // The service's lists disagree with each other for good: not asked over and over.
        repeat(3) { w.recentlyWatched(listOf(ep(9, 1, 1))); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle() }
        assertEquals(3, trakt.showsRead)
    }

    /** A title the provider doesn't know: its spot is kept on the device, for that provider only, until it's taken or cleared. */
    @Test fun aSpotTheProviderRefusesIsKeptHere() = runBlocking {
        prefs.remove("resume.device")
        p = WatchProviders(prefs, listOf(trakt, simkl, mdblist, punchplay), LocalTracker(prefs, Tmdb(prefs)))
        trakt.on = true; p.afterLink("trakt")
        trakt.unknown = setOf(24992)
        val w = com.adamsbuilds.valflix.accounts.WatchState(prefs, p, com.adamsbuilds.valflix.tmdb.Tmdb(prefs))
        p.scrobble(WatchEvent(MediaType.MOVIE, 24992, null, null, 35.0))
        p.scrobble(WatchEvent(MediaType.MOVIE, 9453, null, null, 37.0))
        assertEquals(0.35f, w.movie(24992).progress!!, 0.001f)
        assertEquals("the one Trakt took isn't kept here", null, w.movie(9453).progress)
        assertEquals(listOf(24992), p.spots.entries("trakt").map { it.tmdbId })
        assertTrue(p.spots.entries("simkl").isEmpty())
        // Saved: a restart still has it.
        assertEquals(35f, com.adamsbuilds.valflix.accounts.DeviceSpots(prefs).percent("trakt", "m:24992")!!, 0.001f)
        // Taken now: the service's own spot is used from here on.
        trakt.unknown = emptySet()
        p.scrobble(WatchEvent(MediaType.MOVIE, 24992, null, null, 50.0))
        assertTrue(p.spots.entries("trakt").isEmpty())
    }

    /** Trakt's Up Next can list shows you haven't started: those aren't next episodes. */
    @Test fun unstartedShowsAreNotNextEpisodes() {
        fun started(json: String) = com.adamsbuilds.valflix.accounts.startedShow(org.json.JSONObject(json))
        assertFalse(started("""{"aired":8,"completed":0,"last_watched_at":null,"reset_at":null}"""))
        assertFalse(started("""{"aired":8,"completed":0,"last_watched_at":"2026-12-20T01:00:00.000Z","reset_at":null}"""))
        assertTrue(started("""{"aired":8,"completed":3,"last_watched_at":"2026-12-20T01:00:00.000Z","reset_at":null}"""))
        assertTrue("a rewatch", started("""{"aired":8,"completed":0,"last_watched_at":"2026-12-20T01:00:00.000Z","reset_at":"2026-12-21T01:00:00.000Z"}"""))
        assertTrue(started("""{"last_watched_at":"2026-12-20T01:00:00.000Z"}"""))
    }

    @Test fun clearingAShowForgetsItsKeptSpots() {
        val spots = p.spots
        spots.put("trakt", MediaType.TV, 5, 1, 2, 40f)
        spots.put("trakt", MediaType.TV, 5, 2, 1, 50f)
        spots.put("trakt", MediaType.TV, 55, 1, 1, 60f)
        spots.remove(MediaType.TV, 5, 1)
        assertEquals(null, spots.percent("trakt", "e:5:1:2"))
        assertEquals(50f, spots.percent("trakt", "e:5:2:1")!!, 0.001f)
        spots.remove(MediaType.TV, 5)
        assertEquals(60f, spots.percent("trakt", "e:55:1:1")!!, 0.001f)
        spots.remove(MediaType.TV, 55)
    }

    @Test fun underTwoPercentIsNotSent() = runBlocking {
        trakt.on = true; p.afterLink("trakt")
        p.scrobble(WatchEvent(MediaType.MOVIE, 9, null, null, 0.6))
        p.scrobble(WatchEvent(MediaType.MOVIE, 10, null, null, 2.0))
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
