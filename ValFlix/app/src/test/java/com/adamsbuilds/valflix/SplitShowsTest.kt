package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.accounts.SplitShows
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Monster and The Haunting: one show with seasons on Simkl, a show for each story on TMDb. */
@RunWith(RobolectricTestRunner::class)
class SplitShowsTest {
    private val monster = 1446614
    private val dahmer = 113988
    private val menendez = 225634
    private val gein = 286801
    private val borden = 299939

    /** A Simkl library item with these episodes watched (season to its episodes). */
    private fun item(status: String, next: String?, watched: Map<Int, IntRange>, simkl: Int = monster, tmdb: Int = dahmer) = JSONObject()
        .put("status", status).put("next_to_watch", next ?: JSONObject.NULL).put("last_watched", "S09E09")
        .put("last_watched_at", "2026-12-27T00:00:00Z").put("added_to_watchlist_at", "2026-01-01T00:00:00Z")
        .put("show", JSONObject().put("title", "Monster").put("ids", JSONObject().put("simkl", simkl).put("tmdb", tmdb.toString()).put("imdb", "tt13207736")))
        .put("seasons", JSONArray().apply {
            watched.forEach { (s, eps) -> put(JSONObject().put("number", s).put("episodes", JSONArray().apply {
                eps.forEach { put(JSONObject().put("number", it).put("watched_at", "2026-12-%02dT01:00:00Z".format(it))) }
            })) }
        })

    private fun SplitShows.byShow(o: JSONObject) = split(o).associateBy { it.getJSONObject("show").getJSONObject("ids").getInt("tmdb") }

    @Test fun edGeinGoesToSimklAsMonsterSeasonThree() {
        val s = SplitShows()
        val body = s.body(s.byTmdb(gein)!!, gein, mapOf((1 to 1) to null))!!
        assertEquals("""{"simkl":1446614}""", body.getJSONObject("ids").toString())
        val season = body.getJSONArray("seasons").getJSONObject(0)
        assertEquals(3, season.getInt("number"))
        assertEquals("""[{"number":1}]""", season.getJSONArray("episodes").toString())
        // An episode it doesn't have is never sent as something else.
        assertNull(s.body(s.byTmdb(gein)!!, gein, mapOf((2 to 1) to null)))
    }

    @Test fun blyManorIsNotHillHouse() {
        val s = SplitShows()
        assertEquals(2 to 1, s.byTmdb(109958)!!.toSimkl(109958, 1, 1))
        assertEquals(1 to 1, s.byTmdb(72844)!!.toSimkl(72844, 1, 1))
        assertEquals(Triple(109958, 1, 4), s.of(832722)!!.toTmdb(2, 4))
    }

    @Test fun readBackAsItsOwnShow() {
        val got = SplitShows().byShow(item("watching", "S03E03", mapOf(3 to 1..2)))
        assertEquals(setOf(gein), got.keys)
        val o = got.getValue(gein)
        assertEquals("watching", o.getString("status"))
        assertEquals("S01E03", o.getString("next_to_watch"))
        assertEquals("S01E02", o.getString("last_watched"))
        assertEquals("2026-12-02T01:00:00Z", o.getString("last_watched_at"))
        assertEquals(1, o.getJSONArray("seasons").getJSONObject(0).getInt("number"))
        // The whole show's IMDb id isn't this one's.
        assertTrue(!o.getJSONObject("show").getJSONObject("ids").has("imdb"))
    }

    @Test fun finishingOneStoryDoesntSuggestTheNext() {
        val got = SplitShows().byShow(item("watching", "S02E01", mapOf(1 to 1..10)))
        assertEquals(setOf(dahmer), got.keys)
        assertEquals("completed", got.getValue(dahmer).getString("status"))
        assertTrue(got.getValue(dahmer).isNull("next_to_watch"))
    }

    @Test fun twoStoriesAtOnceEachKeepTheirPlace() {
        val got = SplitShows().byShow(item("watching", "S03E04", mapOf(1 to 1..2, 3 to 1..3)))
        assertEquals("S01E03", got.getValue(dahmer).getString("next_to_watch"))
        assertEquals("S01E04", got.getValue(gein).getString("next_to_watch"))
        // Simkl has nothing after the last one watched (Lizzie Borden finished): Dahmer still goes on.
        val end = SplitShows().byShow(item("watching", null, mapOf(1 to 1..2, 4 to 1..8)))
        assertEquals("S01E03", end.getValue(dahmer).getString("next_to_watch"))
        assertEquals("completed", end.getValue(borden).getString("status"))
    }

    @Test fun planToWatchIsAllOfThem() {
        val got = SplitShows().byShow(item("plantowatch", "S01E01", emptyMap()))
        assertEquals(setOf(dahmer, menendez, gein, borden), got.keys)
        assertTrue(got.values.all { it.getString("status") == "plantowatch" })
    }

    @Test fun resumePointsMoveToo() {
        val o = JSONObject().put("id", 5).put("type", "episode").put("progress", 40.0)
            .put("show", JSONObject().put("ids", JSONObject().put("simkl", monster).put("tmdb", dahmer)))
            .put("episode", JSONObject().put("season", 3).put("number", 2).put("title", "x"))
        val r = SplitShows().resume(o)!!
        assertEquals(gein, r.getJSONObject("show").getJSONObject("ids").getInt("tmdb"))
        assertEquals(1, r.getJSONObject("episode").getInt("season"))
        assertEquals(2, r.getJSONObject("episode").getInt("number"))
        assertEquals(5, r.getInt("id"))
    }

    @Test fun everyOtherShowIsUntouched() {
        val s = SplitShows()
        val o = item("watching", "S03E03", mapOf(3 to 1..2), simkl = 17465, tmdb = 1399)
        assertSame(o, s.split(o).single())
        assertNull(s.byTmdb(1399))
    }

    /** Simkl's own list, as its Will & Grace record has it. */
    @Test fun simklsOwnListIsUsed() {
        val ext = JSONObject("""{"tmdb":[{"ext_id":"74321","seasons":[[9,11]],"episodes":null,"ext_seasons":[[1,3]],"ext_episodes":null},{"ext_id":"74321","seasons":[0],"episodes":[12],"ext_seasons":[0],"ext_episodes":[1]}]}""")
        val first = SplitShows()
        assertTrue(first.learn(1357, 4454, ext))
        assertTrue("nothing new the second time", !first.learn(1357, 4454, ext))
        val s = SplitShows().also { it.load(first.save()) }
        assertEquals(11 to 18, s.byTmdb(74321)!!.toSimkl(74321, 3, 18))
        assertEquals(0 to 12, s.byTmdb(74321)!!.toSimkl(74321, 0, 1))
        assertEquals(Triple(74321, 1, 5), s.of(1357)!!.toTmdb(9, 5))
        assertEquals(Triple(4454, 8, 2), s.of(1357)!!.toTmdb(8, 2))
        assertTrue("null for most titles", !s.learn(1, 2, null))
        // Simkl lists only part of Monster one day: the rest stays known.
        s.learn(monster, dahmer, JSONObject("""{"tmdb":[{"ext_id":"286801","seasons":[3],"episodes":null,"ext_seasons":[1],"ext_episodes":null}]}"""))
        assertEquals(3 to 1, s.byTmdb(gein)!!.toSimkl(gein, 1, 1))
        assertEquals(2 to 1, s.byTmdb(menendez)!!.toSimkl(menendez, 1, 1))
    }

    /** Bly Manor added to the watchlist put Hill House there too. */
    @Test fun onlyTheStoryYouAddedIsOnTheWatchlist() {
        val s = SplitShows()
        s.picks = setOf(109958)
        assertEquals(setOf(109958), s.byShow(item("plantowatch", null, emptyMap(), simkl = 832722, tmdb = 109958)).keys)
        // Another show's pick changes nothing: added on Simkl itself, it's all of them.
        assertEquals(4, s.byShow(item("plantowatch", null, emptyMap())).size)
        // Dahmer started, Ed Gein put on the watchlist: each keeps its own status.
        s.picks = setOf(gein)
        val got = s.byShow(item("watching", "S01E03", mapOf(1 to 1..2)))
        assertEquals(setOf(dahmer, gein), got.keys)
        assertEquals("watching", got.getValue(dahmer).getString("status"))
        assertEquals("plantowatch", got.getValue(gein).getString("status"))
        // Once it's started, it isn't waiting any more.
        assertEquals("watching", s.byShow(item("watching", "S03E02", mapOf(3 to 1..1))).getValue(gein).getString("status"))
    }
}
