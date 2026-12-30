package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.SecureStore
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.Source
import com.adamsbuilds.valflix.servers.Address
import com.adamsbuilds.valflix.servers.Entry
import com.adamsbuilds.valflix.servers.FileFacts
import com.adamsbuilds.valflix.servers.JellyApi
import com.adamsbuilds.valflix.servers.MediaServers
import com.adamsbuilds.valflix.servers.PlexApi
import com.adamsbuilds.valflix.servers.Server
import com.adamsbuilds.valflix.servers.ServerAddress
import com.adamsbuilds.valflix.servers.ServerEpisode
import com.adamsbuilds.valflix.servers.ServerKind
import com.adamsbuilds.valflix.servers.ServerMatch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/** Plex, Jellyfin and Emby, against small made-up servers on this machine. No real names, addresses or sign-ins. */
@RunWith(RobolectricTestRunner::class)
class ServersTest {
    /** Answers "METHOD /path" (the longest start that fits) with a code and a body; keeps what it was asked. */
    private class Fake(val answer: (String, Map<String, String>) -> Pair<Int, String>) {
        val socket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val asked = CopyOnWriteArrayList<String>()
        val url = "http://127.0.0.1:${socket.localPort}"
        init {
            Thread {
                while (!socket.isClosed) {
                    val c = runCatching { socket.accept() }.getOrNull() ?: break
                    Thread {
                        runCatching {
                            c.use {
                                val input = c.getInputStream().buffered()
                                fun line(): String { val b = StringBuilder(); while (true) { val x = input.read(); if (x < 0 || x == '\n'.code) break; if (x != '\r'.code) b.append(x.toChar()) }; return b.toString() }
                                val first = line()
                                val headers = HashMap<String, String>()
                                while (true) { val h = line(); if (h.isBlank()) break; headers[h.substringBefore(':').lowercase()] = h.substringAfter(':').trim() }
                                repeat(headers["content-length"]?.toIntOrNull() ?: 0) { input.read() }
                                val what = first.substringBeforeLast(' ')
                                asked += what
                                val (code, body) = answer(what, headers)
                                val bytes = body.toByteArray()
                                c.getOutputStream().apply {
                                    write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                    write(bytes); flush()
                                }
                            }
                        }
                    }.start()
                }
            }.apply { isDaemon = true }.start()
        }
    }

    private val prefs = Prefs(RuntimeEnvironment.getApplication())
    private val fakes = ArrayList<Fake>()
    private fun fake(answer: (String, Map<String, String>) -> Pair<Int, String>) = Fake(answer).also { fakes += it }
    @After fun stop() = fakes.forEach { it.socket.close() }

    private val movie = ScrapeQuery(imdbId = "tt0000001", isMovie = true, title = "Test Movie", year = 2020, tmdbId = 11)
    private fun episode(s: Int, e: Int) = ScrapeQuery(imdbId = "tt0000002", isMovie = false, season = s, episode = e, title = "Test Show", year = 2021, tmdbId = 22)

    private fun plexSetup(url: String, more: List<Address> = emptyList()) {
        val s = Server("p1", ServerKind.PLEX, "Test Plex", "machine1", addresses = more + Address(url, local = true))
        prefs.set("servers.list", JSONArray(listOf(s.json())).toString())
        prefs.set("server.p1.token", "made-up")
        prefs.set("servers.http", true)
    }

    private fun box(vararg metadata: String, total: Int = metadata.size) = """{"MediaContainer":{"size":${metadata.size},"totalSize":$total,"Metadata":[${metadata.joinToString(",")}]}}"""
    private val plexMovie = """{"ratingKey":"100","type":"movie","title":"Test Movie","year":2020,"addedAt":5,"Guid":[{"id":"imdb://tt0000001"},{"id":"tmdb://11"}],
        "Media":[{"id":"7","width":3840,"height":1600,"videoResolution":"4k","videoCodec":"hevc","audioCodec":"truehd","audioChannels":8,
        "Part":[{"id":1,"key":"/library/parts/1/2/file.mkv","file":"/data/Test.Movie.2020.2160p.REMUX.mkv","size":21474836480,
        "Stream":[{"streamType":1,"codec":"hevc","DOVIPresent":true,"colorTrc":"smpte2084"},{"streamType":2,"selected":true,"extendedDisplayTitle":"English (TRUEHD Atmos 7.1)"},{"streamType":3,"key":"/library/streams/9","codec":"srt","language":"English"}]}]}]}"""
    private val plexShow = """{"ratingKey":"200","type":"show","title":"Test Show","year":2021,"addedAt":6,"Guid":[{"id":"tmdb://22"}]}"""
    private fun plexEpisode(n: Int) = """{"ratingKey":"22$n","type":"episode","title":"Ep","parentIndex":2,"index":$n,"grandparentTitle":"Test Show",
        "Media":[{"id":"8$n","width":1920,"height":1080,"videoCodec":"h264","audioCodec":"eac3","audioChannels":6,"Part":[{"key":"/library/parts/$n/file.mkv","file":"D:\\TV\\Test.Show.S02E0$n.1080p.WEB.mkv","size":2147483648}]}]}"""

    private fun plexAnswer(what: String, headers: Map<String, String>, seasonBroken: Boolean = false): Pair<Int, String> {
        val path = what.substringAfter(' ')
        if (path == "/identity") return 200 to """{"MediaContainer":{"machineIdentifier":"machine1","version":"1"}}"""
        if (headers["x-plex-token"] != "made-up" && "X-Plex-Token=made-up" !in path) return 401 to "{}"
        return when {
            path == "/" -> 200 to """{"MediaContainer":{"friendlyName":"Test Plex","myPlexSubscription":true}}"""
            path.startsWith("/library/metadata/201/children") -> 200 to box(plexEpisode(1).replace("\"parentIndex\":2", "\"parentIndex\":1"))
            path.startsWith("/library/metadata/221") -> 200 to box(plexEpisode(1))
            path == "/library/sections" -> 200 to """{"MediaContainer":{"Directory":[{"key":"1","type":"movie","title":"Movies"},{"key":"2","type":"show","title":"TV"},{"key":"3","type":"artist","title":"Music"}]}}"""
            path.startsWith("/library/sections/1/all") -> 200 to box(plexMovie)
            path.startsWith("/library/sections/2/all") -> 200 to box(plexShow)
            path.startsWith("/library/metadata/100") -> 200 to box(plexMovie)
            path.startsWith("/library/metadata/200/children") -> 200 to box("""{"ratingKey":"201","type":"season","index":1}""", """{"ratingKey":"202","type":"season","index":2}""")
            path.startsWith("/library/metadata/202/children") -> if (seasonBroken) 500 to "nope" else 200 to box(plexEpisode(6), plexEpisode(7))
            path.startsWith("/library/metadata/200/allLeaves") -> 200 to box(plexEpisode(6), plexEpisode(7))
            path.startsWith("/library/metadata/227") -> 200 to box(plexEpisode(7))
            path.startsWith("/library/parts/") -> 200 to "x"
            else -> 404 to "{}"
        }
    }

    private fun search(m: MediaServers, q: ScrapeQuery): List<Source> = runBlocking { m.searches(q).single().second()!! }

    @Test fun plexMovieIsFoundAndDescribed() {
        val f = fake { w, h -> plexAnswer(w, h) }
        plexSetup(f.url)
        val s = search(MediaServers(prefs), movie).single()
        assertEquals("Test.Movie.2020.2160p.REMUX.mkv", s.name)
        assertEquals("4K", s.quality)
        assertEquals(20.0, s.sizeGb, 0.01)
        assertTrue(s.tags.toString(), s.tags.containsAll(listOf("REMUX", "DV", "HDR", "HEVC", "ATMOS", "TRUEHD", "7.1")))
        assertEquals("Plex · Test Plex", s.provider)
        assertEquals("English (srt)", s.subtitles.single().label)
        assertTrue(s.isDirect)
        assertTrue(s.directUrl!!.startsWith(f.url + "/library/parts/1/2/file.mkv?X-Plex-Token="))
        // Nothing with the sign-in in it is kept for Resume with the same source.
        assertFalse("made-up" in com.adamsbuilds.valflix.scrape.SavedSource.write(s))
    }

    @Test fun plexEpisodeIsFoundSeasonBySeason() {
        val f = fake { w, h -> plexAnswer(w, h) }
        plexSetup(f.url)
        val s = search(MediaServers(prefs), episode(2, 7)).single()
        assertEquals("Test.Show.S02E07.1080p.WEB.mkv", s.name)
        assertEquals("1080p", s.quality)
        assertTrue(f.asked.none { "allLeaves" in it })
    }

    @Test fun plexEpisodeIsFoundAllAtOnceWhenASeasonFails() {
        val f = fake { w, h -> plexAnswer(w, h, seasonBroken = true) }
        plexSetup(f.url)
        assertEquals("Test.Show.S02E07.1080p.WEB.mkv", search(MediaServers(prefs), episode(2, 7)).single().name)
        assertTrue(f.asked.any { "allLeaves" in it })
    }

    @Test fun anEpisodeThatIsntThereIsNothingNotAnError() {
        val f = fake { w, h -> plexAnswer(w, h) }
        plexSetup(f.url)
        val m = MediaServers(prefs)
        assertTrue(search(m, episode(2, 9)).isEmpty())
        assertTrue(search(m, episode(5, 1)).isEmpty())
        assertTrue(search(m, movie.copy(tmdbId = 99, imdbId = "tt9999999", title = "Something Else")).isEmpty())
    }

    /** The sign-in goes to a server only once it has said it's the right one. */
    @Test fun signInNeverGoesToAnotherServer() {
        val wrong = fake { _, _ -> 200 to """{"MediaContainer":{"machineIdentifier":"someone-else"}}""" }
        val tokens = CopyOnWriteArrayList<String>()
        val watching = fake { w, h -> h["x-plex-token"]?.let { tokens += it }; if (" /identity" in w) 200 to """{"MediaContainer":{"machineIdentifier":"someone-else"}}""" else 200 to "{}" }
        val right = fake { w, h -> plexAnswer(w, h) }
        plexSetup(right.url, more = listOf(Address(wrong.url, local = true), Address(watching.url, local = true)))
        assertEquals(1, search(MediaServers(prefs), movie).size)
        assertTrue(tokens.isEmpty())
        assertTrue(watching.asked.all { "/identity" in it })
    }

    @Test fun httpIsOnlyUsedWhenAllowed() {
        val f = fake { w, h -> plexAnswer(w, h) }
        plexSetup(f.url)
        prefs.set("servers.http", false)
        // Not one at home.
        prefs.set("servers.list", JSONArray(listOf(Server("p1", ServerKind.PLEX, "Test Plex", "machine1", addresses = listOf(Address(f.url))).json())).toString())
        val m = MediaServers(prefs)
        val why = runCatching { search(m, movie) }.exceptionOrNull()
        assertEquals("only answers on an address that isn't secure", (why as com.adamsbuilds.valflix.servers.ServerProblem).why)
        assertTrue(f.asked.all { "/identity" in it })
    }

    /** Your own Plex server at home over plain http, as with Jellyfin; not one shared with you, whose home addresses are someone else's. */
    @Test fun yourOwnPlexServerAtHomeNeedsNoHttps() {
        val f = fake { w, h -> plexAnswer(w, h) }
        plexSetup(f.url)
        prefs.set("servers.http", false)
        fun set(owned: Boolean) { prefs.set("servers.list", JSONArray(listOf(Server("p1", ServerKind.PLEX, "Test Plex", "machine1", addresses = listOf(Address(f.url, local = true)), owned = owned).json())).toString()) }
        set(true)
        assertEquals(1, search(MediaServers(prefs), movie).size)
        set(false)
        assertTrue(runCatching { search(MediaServers(prefs), movie) }.isFailure)
    }

    /** A server that's stuck: the add-ons' results don't wait long for it, and not at all when it was stuck a moment ago. */
    @Test fun aServerThatDoesntAnswerIsntWaitedForLong() {
        val s = com.adamsbuilds.valflix.scrape.Scrapers.Companion
        assertEquals(9_000L, s.serverWait(started = 0, restIn = 5_000, away = false))
        assertEquals(8_000L, s.serverWait(started = 0, restIn = 500, away = false))
        assertEquals(5_000L, s.serverWait(started = 0, restIn = 5_000, away = true))
        val f = fake { w, h -> plexAnswer(w, h) }
        plexSetup(f.url)
        val m = MediaServers(prefs)
        search(m, movie)
        assertFalse(m.awayNow("Plex · Test Plex"))
        f.socket.close()
        assertTrue(runCatching { search(m, movie) }.isFailure)
        assertTrue(m.awayNow("Plex · Test Plex"))
    }

    @Test fun aRefusedFileSaysWhy() {
        val f = fake { w, h -> if ("/library/parts/" in w) 403 to "<html>Remote playback requires a Remote Watch Pass</html>" else plexAnswer(w, h) }
        plexSetup(f.url)
        val m = MediaServers(prefs)
        val s = search(m, movie).single()
        assertNull(runBlocking { m.play(s.server!!) })
        assertTrue(m.lastRefusal!!, m.lastRefusal!!.startsWith("Plex says watching away from home needs"))
        assertFalse(m.maybeLater)
        val gone = fake { w, h -> if ("/library/parts/" in w) 404 to "" else plexAnswer(w, h) }
        plexSetup(gone.url)
        val m2 = MediaServers(prefs)
        assertNull(runBlocking { m2.play(search(m2, movie).single().server!!) })
        assertTrue(m2.lastRefusal!!, "isn't there any more" in m2.lastRefusal!!)
    }

    /** A file that takes long to open isn't a refusal: the player gets it, over the same address. */
    @Test fun aSlowFileIsLeftToThePlayer() {
        val f = fake { w, h -> if ("/library/parts/" in w) Thread.sleep(3_000); plexAnswer(w, h) }
        plexSetup(f.url)
        val m = MediaServers(prefs).apply { fileWaitMs = 400 }
        val s = search(m, movie).single()
        val started = System.currentTimeMillis()
        val url = runBlocking { m.play(s.server!!) }!!
        assertTrue(url.startsWith(s.directUrl!!))
        assertNull(m.lastRefusal)
        assertTrue(System.currentTimeMillis() - started < 2_500)
    }

    private fun waitFor(what: String, test: () -> Boolean) { repeat(100) { if (test()) return; Thread.sleep(50) }; throw AssertionError(what) }

    /** The file and the check-ins carry the same session, so Plex counts them as one play that's being watched. */
    @Test fun plexIsToldWhatsPlaying() {
        val told = CopyOnWriteArrayList<Pair<String, String?>>()
        val f = fake { w, h ->
            if ("/:/timeline" in w) { told += w to h["x-plex-session-identifier"]; 200 to if ("time=90000" in w) """{"MediaContainer":{"size":0,"terminationCode":2006,"terminationText":"Made-up reason"}}""" else """{"MediaContainer":{"size":0}}""" }
            else plexAnswer(w, h)
        }
        plexSetup(f.url)
        val m = MediaServers(prefs)
        val s = search(m, movie).single()
        val url = runBlocking { m.play(s.server!!) }!!
        val session = Regex("X-Plex-Session-Identifier=([^&]+)").find(url)!!.groupValues[1]
        assertTrue("X-Plex-Client-Identifier=" in url)
        assertTrue(m.checksIn(url))
        assertFalse(m.checksIn("https://example.com/file.mkv"))
        m.checkIn(url, "playing", 60_000, 600_000)
        waitFor("told playing") { told.size == 1 }
        val (asked, id) = told.single()
        assertEquals(session, id)
        assertTrue(asked, "ratingKey=100&key=%2Flibrary%2Fmetadata%2F100&state=playing&time=60000&duration=600000" in asked)
        assertFalse("made-up" in asked)
        assertNull(m.ended(url))
        m.checkIn(url, "paused", 90_000, 600_000)
        waitFor("ended") { m.ended(url) != null }
        assertEquals("Made-up reason", m.ended(url))
        // Another play of the same file is another session.
        assertFalse(session in runBlocking { m.play(s.server!!) }!!)
    }

    /** Busy on one address: another one of the same server gets a try; busy everywhere is worth trying again later. */
    @Test fun aBusyServerIsTriedOnItsOtherAddress() {
        val busy = fake { w, h -> if ("/library/parts/" in w) 503 to "" else plexAnswer(w, h) }
        val fine = fake { w, h -> plexAnswer(w, h) }
        plexSetup(fine.url)
        val both = Server("p1", ServerKind.PLEX, "Test Plex", "machine1", addresses = listOf(Address(busy.url, local = true), Address(fine.url)))
        prefs.set("servers.list", JSONArray(listOf(both.json())).toString())
        val m = MediaServers(prefs)
        val ref = search(m, movie).single().server!!
        assertTrue(runBlocking { m.play(ref) }!!.startsWith(fine.url))
        fine.socket.close()
        val alone = MediaServers(prefs)
        assertNull(runBlocking { alone.play(ref) })
        assertTrue(alone.maybeLater)
        assertTrue(alone.lastRefusal!!, "too busy" in alone.lastRefusal!!)
    }

    /** Plex servers keep their names; Jellyfin and Emby go by what they are, until there are two or you name one. */
    @Test fun serversAreNamed() {
        fun set(vararg s: Server): MediaServers { prefs.set("servers.list", JSONArray(s.map { it.json() }).toString()); return MediaServers(prefs) }
        val plex = Server("p1", ServerKind.PLEX, "Living Room", "m1")
        val jelly = Server("j1", ServerKind.JELLYFIN, "DESKTOP-ABC123", "m2")
        val emby = Server("e1", ServerKind.EMBY, "NAS", "m3")
        val m = set(plex, jelly, emby)
        assertEquals(listOf("Plex · Living Room", "Jellyfin", "Emby"), m.all().map { m.label(it) })
        assertEquals("", m.shortName(m.get("j1")!!))
        val two = set(plex, jelly, jelly.copy(id = "j2", name = "DESKTOP-XYZ"))
        assertEquals(listOf("Plex · Living Room", "Jellyfin · DESKTOP-ABC123", "Jellyfin · DESKTOP-XYZ"), two.all().map { two.label(it) })
        m.rename("j1", " Den ")
        m.rename("p1", "Upstairs")
        assertEquals(listOf("Plex · Upstairs", "Jellyfin · Den", "Emby"), m.all().map { m.label(it) })
        // Kept for next time, and undone by leaving it empty.
        val later = MediaServers(prefs)
        assertEquals("Jellyfin · Den", later.label(later.get("j1")!!))
        later.rename("j1", "")
        assertEquals("Jellyfin", later.label(later.get("j1")!!))
    }

    /** The card mark for every mix of servers can be drawn. */
    @Test fun serverMarksAreDrawn() {
        val all = ServerKind.entries
        (all.map { listOf(it) } + listOf(all.take(2), all.takeLast(2), all.toList())).forEach { kinds ->
            assertEquals(maxOf(2, kinds.size), com.adamsbuilds.valflix.ui.serverIcon(kinds).root.size)
        }
    }

    @Test fun libraryIsReadAndMarked() {
        val f = fake { w, h -> plexAnswer(w, h) }
        plexSetup(f.url)
        val m = MediaServers(prefs)
        m.refresh(force = true)
        runBlocking { repeat(100) { if (!m.hasMovie(11) || !m.hasShow(22)) delay(50) } }
        assertTrue(m.hasMovie(11) && m.hasShow(22))
        assertFalse(m.hasMovie(22))
        runBlocking { m.loadSeason(22, 2) }
        assertTrue(m.hasEpisode(22, 2, 7))
        assertEquals(listOf(ServerKind.PLEX), m.episodeOn(22, 2, 7))
        assertFalse(m.hasEpisode(22, 2, 8))
        // The log's summary: counts, but neither the sign-in nor anyone's address in full.
        val log = m.forLog().joinToString("\n")
        assertTrue(log, "1 movies, 1 shows" in log)
        assertFalse("made-up" in log)
        // The test goes through every step without a failure.
        val lines = ArrayList<String>()
        runBlocking { m.test("p1") { lines += it } }
        assertTrue(lines.joinToString("\n"), lines.none { it.startsWith("✗") } && lines.any { "Would play: 4K" in it } && lines.any { "Would play: 1080p" in it })
    }

    private fun jellyAnswer(emby: Boolean, what: String, headers: Map<String, String>): Pair<Int, String> {
        var path = what.substringAfter(' ')
        if (emby) { if (!path.startsWith("/emby/")) return 404 to ""; path = path.removePrefix("/emby") }
        val auth = headers["authorization"].orEmpty()
        val signedIn = if (emby) headers["x-emby-token"] == "tok" || "api_key=tok" in path else "Token=\"tok\"" in auth || "ApiKey=tok" in path
        if (path == "/System/Info/Public") return 200 to """{"ServerName":"Home","Version":"12.0.1","Id":"abc"${if (emby) "" else ",\"ProductName\":\"Jellyfin Server\""}}"""
        if (path == "/QuickConnect/Enabled") return 200 to "true"
        if (path == "/Users/AuthenticateByName") return if (auth.startsWith(if (emby) "Emby " else "MediaBrowser ")) 200 to """{"AccessToken":"tok","User":{"Id":"u1","Name":"someone"}}""" else 401 to ""
        if (!signedIn) return 401 to ""
        val streams = """"MediaStreams":[{"Type":"Video","Codec":"hevc","Width":1920,"Height":1080,"VideoRangeType":"SDR","VideoRange":"SDR"},{"Type":"Audio","Codec":"aac","Channels":2,"IsDefault":true},{"Type":"Subtitle","Codec":"subrip","Index":3,"IsExternal":true,"Language":"eng"}]"""
        val ep = """{"Id":"e7","Type":"Episode","ParentIndexNumber":2,"IndexNumber":7,"IndexNumberEnd":8,"MediaSources":[{"Id":"m7","Path":"/tv/Test Show/S02E07-E08.mkv","Size":1073741824,"Container":"mkv",$streams}]}"""
        return when {
            path.startsWith(if (emby) "/Users/u1/Views" else "/UserViews") -> 200 to """{"Items":[{"Id":"v1","Name":"Shows","CollectionType":"tvshows"},{"Id":"v2","Name":"Books","CollectionType":"books"}]}"""
            path.startsWith(if (emby) "/Users/u1/Items/e7" else "/Items/e7") -> 200 to ep
            path.startsWith(if (emby) "/Users/u1/Items?" else "/Items?") -> 200 to """{"TotalRecordCount":1,"Items":[{"Id":"s1","Type":"Series","Name":"Test Show","ProductionYear":2021,"DateCreated":"2026-01-02T03:04:05.0000000Z","ProviderIds":{"Tmdb":"22","Imdb":"tt0000002"}}]}"""
            path.startsWith("/Shows/s1/Seasons") -> 200 to """{"Items":[{"Id":"se2","IndexNumber":2}]}"""
            path.startsWith("/Shows/s1/Episodes") -> 200 to """{"Items":[$ep,{"Id":"e9","ParentIndexNumber":2,"IndexNumber":9,"LocationType":"Virtual"}]}"""
            path.startsWith("/Videos/e7/stream") -> 206 to "x"
            else -> 404 to ""
        }
    }

    private fun jellyRun(kind: ServerKind) {
        val f = fake { w, h -> jellyAnswer(kind == ServerKind.EMBY, w, h) }
        val m = MediaServers(prefs)
        val found = runBlocking { m.look(kind, f.url + "/web/index.html") }.first
        assertNotNull(found)
        assertEquals(kind == ServerKind.JELLYFIN, found!!.quickConnect)
        assertNull(runBlocking { m.signIn(found, "someone", "secret") })
        assertFalse("secret" in prefs.str("servers.list"))
        // The second half of a file with two episodes in it.
        val s = search(m, episode(2, 8)).single()
        assertEquals("S02E07-E08.mkv", s.name)
        assertEquals("1080p", s.quality)
        assertEquals("English (srt)", s.subtitles.single().label)
        assertTrue(s.subtitles.single().url.contains("/Videos/e7/m7/Subtitles/3/Stream.srt?"))
        val url = runBlocking { m.play(s.server!!) }
        assertNotNull(m.lastRefusal, url)
        assertTrue(search(m, episode(2, 9)).isEmpty())
        // Jellyfin 12 took the old ways of signing in away.
        if (kind == ServerKind.JELLYFIN) assertTrue(f.asked.none { "api_key" in it || "/emby" in it || "/Users/u1/Items" in it })
    }

    @Test fun jellyfinFromAddressToFile() = jellyRun(ServerKind.JELLYFIN)
    @Test fun embyFromAddressToFile() = jellyRun(ServerKind.EMBY)

    @Test fun aJellyfinServerIsntAddedAsEmby() {
        val f = fake { _, _ -> 200 to """{"ServerName":"Home","Id":"abc","ProductName":"Jellyfin Server"}""" }
        val (found, why) = runBlocking { MediaServers(prefs).look(ServerKind.EMBY, f.url) }
        assertNull(found)
        assertTrue("Jellyfin" in why!!)
    }

    @Test fun addressesAreUnderstood() {
        assertEquals(listOf("https://media.example.com"), ServerAddress.candidates("https://media.example.com/web/#/home"))
        assertEquals(listOf("http://192.168.1.5:8096", "http://192.168.1.5", "https://192.168.1.5"), ServerAddress.candidates("192.168.1.5"))
        assertEquals(listOf("https://media.example.com", "http://media.example.com"), ServerAddress.candidates(" media.example.com/ "))
        assertEquals(listOf("https://example.com/jellyfin"), ServerAddress.candidates("https://example.com/jellyfin/"))
        assertTrue(ServerAddress.candidates("ftp://x").isEmpty())
        assertTrue(listOf("10.0.0.2", "172.20.1.1", "100.100.1.1", "nas", "nas.local").all { ServerAddress.isPrivate(it) })
        assertTrue(listOf("172.32.0.1", "8.8.8.8", "example.com").none { ServerAddress.isPrivate(it) })
    }

    /** What a log shows: enough to tell addresses apart, never the whole address or a sign-in. */
    @Test fun logsHideAddressesAndSignIns() {
        assertEquals("203.0.x.x:9998", ServerAddress.forLog("http://203.0.113.9:9998/x"))
        assertEquals("203-0-x-x.plex.direct:32400", ServerAddress.forLog("https://203-0-113-9.0123456789abcdef0123456789abcdef.plex.direct:32400"))
        assertEquals("me….com", ServerAddress.forLog("https://media.example.com"))
        AppLog.shorten("media.example.com", "me….com")
        val line = AppLog.redact("Unable to connect to media.example.com and 203-0-113-9.0123456789abcdef0123456789abcdef.plex.direct ?X-Plex-Token=abc&ApiKey=def api_key=ghi Authorization: MediaBrowser Token=\"jkl\"")
        listOf("media.example", "113", "abc&", "def ", "ghi", "jkl").forEach { assertFalse("$it in $line", it in line) }
        assertTrue(SecureStore.isSecret("plex.token") && SecureStore.isSecret("server.p1a2b.token"))
        assertFalse(SecureStore.isSecret("servers.list"))
    }

    @Test fun titlesAreMatchedByIdFirst() {
        val all = listOf(
            Entry(false, "1", 11, "", "Anything", 1999, 0), Entry(true, "2", 11, "", "A show with the same number", 2020, 0),
            Entry(false, "3", 0, "", "Test Movie", 2021, 0), Entry(false, "4", 77, "", "Test Movie", 2020, 0), Entry(false, "5", 0, "tt0000001", "Other name", 0, 0),
        )
        assertEquals(listOf("1"), ServerMatch.find(all, movie).first.map { it.item })
        assertEquals(listOf("5"), ServerMatch.find(all.drop(1), movie).first.map { it.item })
        // By name only what the server has no ids for: "4" says it's another movie.
        assertEquals(listOf("3"), ServerMatch.find(all.drop(1).dropLast(1), movie).first.map { it.item })
        val e = Entry(true, "9", 22, "tt1", "Tab\there", 2021, 5)
        assertEquals(e.copy(title = "Tab here"), Entry.read(e.line()))
    }

    @Test fun animeKeptAsOneSeasonIsFoundByItsRunningNumber() {
        val one = (1..30).map { ServerEpisode(1, it, "$it", emptyList()) }
        val q = episode(2, 3).copy(isAnime = true, absoluteEpisode = 15)
        assertEquals("15", ServerMatch.episode(one, q).single().item)
        assertTrue(ServerMatch.episode(one, q.copy(isAnime = false)).isEmpty())
        assertTrue(ServerMatch.episode(one + ServerEpisode(2, 1, "x", emptyList()), q).isEmpty())
    }

    @Test fun oldPlexIdsAndFilesWithoutNames() {
        assertEquals(603, PlexApi.entry(JSONObject("""{"type":"movie","ratingKey":"1","title":"x","guid":"com.plexapp.agents.themoviedb://603?lang=en"}"""))!!.tmdb)
        val f = PlexApi.files(JSONObject("""{"ratingKey":"1","title":"Test Movie","year":2020,"Media":[{"id":1,"videoResolution":"1080","videoCodec":"h264","Part":[{"key":"/p","size":1},{"key":"/q","size":1}]}]}""")).single()
        assertEquals("Test Movie (2020) 1080p h264", f.name)
        assertEquals("1080p", f.quality)
        assertEquals(2, f.parts)
        assertEquals("720p", FileFacts.quality(1280, 536, ""))
        val disc = JSONObject("""{"Id":"1","MediaSources":[{"Id":"1","Path":"/x/BDMV","VideoType":"BluRay"}]}""")
        assertTrue(JellyApi.files(disc, ServerKind.JELLYFIN).isEmpty())
    }

    /** Settings sent to another device: the servers go along, this device's own id with them doesn't. */
    @Test fun anotherDeviceGetsAnIdOfItsOwn() {
        org.junit.Assert.assertFalse(com.adamsbuilds.valflix.core.Prefs.transferable("servers.device"))
        org.junit.Assert.assertTrue(com.adamsbuilds.valflix.core.Prefs.transferable("servers.list"))
        org.junit.Assert.assertTrue(com.adamsbuilds.valflix.core.Prefs.transferable("server.abc.token"))
    }
}
