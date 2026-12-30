package com.adamsbuilds.valflix

import android.content.Intent
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.player.KodiRemote
import com.adamsbuilds.valflix.player.KodiWatch
import com.adamsbuilds.valflix.player.PlayClock
import com.adamsbuilds.valflix.player.PlayRequest
import com.adamsbuilds.valflix.player.PlayWith
import com.adamsbuilds.valflix.player.Playback
import com.adamsbuilds.valflix.player.PlayerApps
import com.adamsbuilds.valflix.tmdb.MediaType
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/** Following a video in Kodi, against a made-up Kodi that answers its remote control the way Kodi does. */
@RunWith(RobolectricTestRunner::class)
class OtherPlayerTest {
    private val link = "https://files.example.com/dl/abc/Some.Movie.2020.mkv?token=made-up"

    private class Kodi {
        val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val asked = CopyOnWriteArrayList<String>()
        @Volatile var file: String? = null
        @Volatile var at = 0L
        @Volatile var speed = 1
        /** Seconds of video that go by with each question about where it is. */
        @Volatile var step = 60_000L
        @Volatile var endsAt = Long.MAX_VALUE
        private val open = CopyOnWriteArrayList<java.net.Socket>()
        /** The connection breaks, and a new one can be made. */
        fun drop() = open.forEach { runCatching { it.close() } }
        /** Kodi is gone, and whoever was connected with it. */
        fun shut() { runCatching { socket.close() }; drop() }
        init {
            Thread {
                while (!socket.isClosed) {
                    val c = runCatching { socket.accept() }.getOrNull() ?: break
                    open += c
                    Thread {
                        runCatching {
                            while (true) {
                                val o = JSONObject(KodiRemote.next(c.getInputStream()) ?: break)
                                val what = o.getString("method")
                                asked += what
                                val p = o.optJSONObject("params")
                                val result: Any = when (what) {
                                    "Player.GetActivePlayers" -> if (file == null) JSONArray() else JSONArray().put(JSONObject().put("playerid", 1).put("type", "video"))
                                    "Player.GetItem" -> JSONObject().put("item", JSONObject().put("label", "a \"}{\" name").put("file", file.orEmpty()))
                                    "Player.GetProperties" -> {
                                        at += step
                                        if (at >= endsAt) file = null
                                        JSONObject().put("time", KodiWatch.time(at)).put("totaltime", KodiWatch.time(6_000_000)).put("speed", speed)
                                    }
                                    "Player.Seek" -> { at = KodiWatch.ms(p!!.getJSONObject("value").getJSONObject("time")); JSONObject() }
                                    else -> "OK"
                                }
                                // Its own announcements come in between, with nothing to separate them.
                                val out = """{"jsonrpc":"2.0","method":"Player.OnSeek","params":{"data":"x } \" {"}}""" + JSONObject().put("jsonrpc", "2.0").put("id", o.getInt("id")).put("result", result)
                                c.getOutputStream().apply { write(out.toByteArray()); flush() }
                            }
                        }
                    }.start()
                }
            }.apply { isDaemon = true }.start()
        }
    }

    private val kodi = Kodi()
    @After fun close() = kodi.socket.close()

    private fun watch(start: Long = 0, spots: MutableList<Long> = ArrayList()) =
        KodiWatch(link, start, KodiRemote(kodi.socket.localPort), stepMs = 20, connectMs = 400, openMs = 600) { pos, _, _ -> spots += pos }

    @Test fun kodiIsFollowedThenClosed() {
        kodi.file = link; kodi.endsAt = 3_000_000
        val spots = ArrayList<Long>()
        val w = watch(start = 1_800_000, spots = spots)
        var before = false
        val end = runBlocking { w.run { before = "Application.Quit" !in kodi.asked } }
        assertEquals(KodiWatch.End.STOPPED, end)
        assertTrue("your place is saved before Kodi closes", before)
        assertTrue("Player.Seek" in kodi.asked)
        assertTrue("Application.Quit" in kodi.asked)
        assertEquals(6_000_000L, w.dur)
        assertTrue("${w.pos}", w.pos in 2_900_000..3_000_000)
        assertTrue(spots.toString(), spots.size > 5)
    }

    /** Something else was put on in Kodi: that's yours, and Kodi stays open. */
    @Test fun kodiStaysOpenForSomethingElse() {
        kodi.file = link; kodi.step = 1_000
        val w = KodiWatch(link, 0, KodiRemote(kodi.socket.localPort), stepMs = 20, connectMs = 400, openMs = 600) { pos, _, _ -> if (pos > 5_000) kodi.file = "smb://nas/Other.mkv" }
        assertEquals(KodiWatch.End.SOMETHING_ELSE, runBlocking { w.run {} })
        assertFalse("Application.Quit" in kodi.asked)
        assertTrue(w.pos in 5_000..8_000)
    }

    @Test fun kodiThatNeverPlaysItIsLeftAlone() {
        kodi.file = "smb://nas/Other.mkv"
        assertEquals(KodiWatch.End.NEVER_PLAYED, runBlocking { watch().run {} })
        assertFalse("Application.Quit" in kodi.asked)
        kodi.socket.close()
        assertEquals(KodiWatch.End.NO_ANSWER, runBlocking { KodiWatch(link, 0, KodiRemote(1), stepMs = 20, connectMs = 200).run {} })
    }

    @Test fun comingBackByYourselfClosesKodiToo() {
        kodi.file = link; kodi.step = 1_000
        lateinit var w: KodiWatch
        w = KodiWatch(link, 0, KodiRemote(kodi.socket.localPort), stepMs = 20, connectMs = 400, openMs = 600) { pos, _, _ -> if (pos > 4_000) w.cameBack = true }
        assertEquals(KodiWatch.End.CAME_BACK, runBlocking { w.run {} })
        assertTrue("Application.Quit" in kodi.asked)
    }

    /** Each player has its own words for where it stopped. */
    @Test fun whatThePlayersSayWhenTheyClose() {
        val vlc = PlayerApps.said(Intent().putExtra("extra_position", 90_000L).putExtra("extra_duration", 600_000L))
        assertEquals(90_000L to 600_000L, vlc.pos to vlc.dur)
        val mx = PlayerApps.said(Intent().putExtra("position", 90_000).putExtra("duration", 600_000).putExtra("end_by", "user"))
        assertEquals(90_000L to 600_000L, mx.pos to mx.dur)
        assertFalse(mx.finished)
        assertTrue(PlayerApps.said(Intent().putExtra("end_by", "playback_completion")).finished)
        assertEquals(0L, PlayerApps.said(null).pos)
    }

    /** An app that isn't there (any more) means ValFlix plays; "Another app" from before the list asks. */
    @Test fun thePlayerThatsChosen() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app)
        assertEquals(PlayWith.ValFlix, PlayerApps.chosen(app, prefs))
        PlayerApps.set(prefs, PlayerApps.ASK)
        assertEquals(PlayWith.Ask, PlayerApps.chosen(app, prefs))
        PlayerApps.set(prefs, "com.example.gone")
        assertEquals(PlayWith.ValFlix, PlayerApps.chosen(app, prefs))
        prefs.playerApp = ""
        assertEquals(PlayWith.Ask, PlayerApps.chosen(app, prefs))
        PlayerApps.set(prefs, PlayerApps.OWN)
        assertEquals(PlayWith.ValFlix, PlayerApps.chosen(app, prefs))
    }

    @Test fun aRequestComesThroughWhole() {
        val r = PlayRequest(link, "Show", "S1 E2", MediaType.TV, 7, 0, 2, "tv|7|Show||", resumePercent = 40f, resumeMs = 5_000L)
        assertEquals(r, Playback.read(Playback.write(Intent(), r)))
        val m = PlayRequest(link, "Film", "", MediaType.MOVIE, 8, null, null, "", startOver = true)
        assertEquals(m, Playback.read(Playback.write(Intent(), m)))
    }

    /** Kodi can hang and go on: that isn't the end of it. */
    @Test fun kodiThatHangsForAMomentIsStillFollowed() {
        val port = kodi.socket.localPort
        kodi.file = link; kodi.step = 1_000
        var heard = 0
        val w = KodiWatch(link, 0, KodiRemote(port), stepMs = 20, connectMs = 400, openMs = 600, lostMs = 300) { _, _, _ ->
            heard++
            if (heard == 3) kodi.drop()
            if (heard == 8) kodi.file = null
        }
        assertEquals(KodiWatch.End.STOPPED, runBlocking { w.run {} })
        assertEquals(8, heard)
        // Gone for good: over after a while, not at once.
        val other = Kodi().apply { file = link; step = 1_000 }
        val gone = KodiWatch(link, 0, KodiRemote(other.socket.localPort), stepMs = 20, connectMs = 400, openMs = 600, lostMs = 300) { pos, _, _ -> if (pos > 3_000) other.shut() }
        val started = System.currentTimeMillis()
        assertEquals(KodiWatch.End.KODI_CLOSED, runBlocking { gone.run {} })
        assertTrue(System.currentTimeMillis() - started >= 300)
    }

    /** What Plex is told while an app plays that says nothing itself. */
    @Test fun theClockStandsInForAPlayer() {
        val min = 60_000L
        assertEquals(30 * min, PlayClock.at(20 * min, 10 * min, 60 * min))
        assertEquals("not counted as watched on a guess", 51 * min, PlayClock.at(20 * min, 40 * min, 60 * min))
        assertEquals("never behind where it started", 55 * min, PlayClock.at(55 * min, min, 60 * min))
        assertNull(PlayClock.at(20 * min, 71 * min, 60 * min))
        assertEquals(25 * min, PlayClock.at(0, 25 * min, 0))
        assertNull(PlayClock.at(0, 241 * min, 0))
    }

    /** Kodi under another name, whether or not its screens were renamed with it. */
    @Test fun kodiUnderAnotherNameIsKnown() {
        assertTrue(PlayerApps.looksLikeKodi(listOf("com.example.build.Splash" to false, "com.example.build.Main" to true)))
        assertTrue(PlayerApps.looksLikeKodi(listOf("org.xbmc.kodi.Splash" to false, "org.xbmc.kodi.Main" to true, "org.xbmc.kodi.XBMCSearchableActivity" to false)))
        assertFalse(PlayerApps.looksLikeKodi(listOf("com.example.player.Main" to false, "com.example.player.Splash" to false)))
        assertFalse(PlayerApps.looksLikeKodi(listOf("com.example.game.Main" to true)))
    }

    /** The same link twice is one VLC has a place of its own in. */
    @Test fun aServersLinkIsNewEachTime() {
        val url = "http://192.0.2.10:8096/Videos/1/stream?static=true&ApiKey=made-up"
        val a = PlayerApps.fresh(url, true, 1_000_000); val b = PlayerApps.fresh(url, true, 2_000_000)
        assertTrue(a.startsWith("$url&vf=") && a != b)
        assertEquals(link, PlayerApps.fresh(link, false, 1_000_000))
        assertTrue(PlayerApps.fresh("http://192.0.2.10/x", true, 5).startsWith("http://192.0.2.10/x?vf="))
    }

    @Test fun theSameLinkIsRecognised() {
        assertTrue(KodiWatch.same("https://files.example.com/dl/abc/Some.Movie.2020.mkv", link))
        assertTrue(KodiWatch.same("https://h.example/a%20b/c+d.mkv", "https://h.example/a b/c+d.mkv?x=1"))
        assertTrue(KodiWatch.same("https://me:secret@h.example/x.mkv|User-Agent=k", "https://h.example/x.mkv"))
        assertFalse(KodiWatch.same("", link))
        assertFalse(KodiWatch.same("https://files.example.com/dl/abc/Other.mkv", link))
        assertEquals(5_025_250L, KodiWatch.ms(KodiWatch.time(5_025_250)))
        assertNull(KodiRemote.next("{\"cut\":".byteInputStream()))
    }
}
