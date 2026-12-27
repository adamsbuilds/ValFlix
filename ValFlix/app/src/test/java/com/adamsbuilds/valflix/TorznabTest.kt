package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.Scrapers
import com.adamsbuilds.valflix.scrape.TorrentIndexers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Torrent indexers the user adds (Torznab), and cache marks from the user's own add-ons. */
@RunWith(RobolectricTestRunner::class)
class TorznabTest {
    private val feed = """<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:torznab="http://torznab.com/schemas/2015/feed">
<channel>
<item>
  <title>Some.Movie.2020.1080p.BluRay.x264-GRP</title>
  <guid>https://indexer.example/details/1</guid>
  <link>https://indexer.example/dl/1.torrent</link>
  <size>8589934592</size>
  <enclosure url="https://indexer.example/dl/1.torrent" length="8589934592" type="application/x-bittorrent" />
  <torznab:attr name="seeders" value="42" />
  <torznab:attr name="infohash" value="0123456789ABCDEF0123456789ABCDEF01234567" />
</item>
<item>
  <title><![CDATA[Some Show S01E02 720p WEB h264 & more]]></title>
  <link>magnet:?xt=urn:btih:89abcdef0123456789abcdef0123456789abcdef&amp;dn=x</link>
  <torznab:attr name="size" value="1073741824"/>
  <torznab:attr name="seeders" value="5"/>
</item>
<item>
  <title>Only.A.Torrent.File.2021.2160p</title>
  <link>https://indexer.example/dl/3.torrent</link>
</item>
</channel>
</rss>"""

    @Test fun readsTorznabItems() {
        val items = TorrentIndexers.parse(feed)
        assertEquals(3, items.size)
        assertEquals("0123456789abcdef0123456789abcdef01234567", items[0].hash)
        assertEquals(42, items[0].seeders)
        assertEquals(8.0, items[0].sizeGb, 0.001)
        assertEquals("Some Show S01E02 720p WEB h264 & more", items[1].title)
        assertEquals("89abcdef0123456789abcdef0123456789abcdef", items[1].hash)
        assertEquals(1.0, items[1].sizeGb, 0.001)
        assertNull(items[2].hash)
        assertEquals("https://indexer.example/dl/3.torrent", items[2].torrentUrl)
    }

    @Test fun normalizesFeedAddresses() {
        assertEquals("http://host:9117/api/v2.0/indexers/all/results/torznab",
            TorrentIndexers.normalize("http://host:9117/api/v2.0/indexers/all/results/torznab/api?apikey=x&t=caps"))
        assertEquals("http://host:9696/3", TorrentIndexers.normalize("http://host:9696/3/api"))
        assertEquals("http://host:9696/3", TorrentIndexers.normalize("http://host:9696/3/"))
    }

    @Test fun infoHashFromTorrentFile() {
        val info = "d6:lengthi1024e4:name8:file.mkv12:piece lengthi16384e6:pieces20:AAAAAAAAAAAAAAAAAAAAe"
        val torrent = "d8:announce18:http://tracker/ann13:creation datei1700000000e4:info${info}e"
        val expected = java.security.MessageDigest.getInstance("SHA-1").digest(info.toByteArray(Charsets.ISO_8859_1))
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, TorrentIndexers.infoHash(torrent.toByteArray(Charsets.ISO_8859_1)))
        assertNull(TorrentIndexers.infoHash("not a torrent".toByteArray()))
    }

    @Test fun addOnCacheMarks() {
        assertEquals(setOf("rd"), Scrapers.cacheMarks("[RD+] Some Add-on\n4k"))
        assertEquals(setOf("ad", "tb"), Scrapers.cacheMarks("[AD+] [TB⚡]"))
        assertTrue(Scrapers.cacheMarks("[RD download] 1080p").isEmpty())
        assertTrue(Scrapers.cacheMarks("WORD+ BIRD+").isEmpty())
        val stream = JSONObject("""{"name":"[RD+] Add-on\n4k","title":"Movie.2020.2160p.mkv\n💾 10 GB 👤 5","infoHash":"0123456789abcdef0123456789abcdef01234567"}""")
        assertEquals(setOf("rd"), Scrapers.parseStremioStream(stream)?.cachedHint)
    }

    @Test fun debridAddOnLinksKeepTheirTorrent() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val cached = Scrapers.parseStremioStream(JSONObject(
            """{"name":"[RD+] Add-on\n4k","title":"Movie.2020.2160p.mkv\n💾 10 GB","url":"https://addon.example/resolve/realdebrid/KEY/$hash/null/0/Movie.2020.2160p.mkv"}""",
        ))!!
        assertEquals(hash, cached.urlHash)
        assertEquals("rd", cached.urlDebrid)
        assertEquals(setOf("rd"), cached.cachedHint)
        val download = Scrapers.parseStremioStream(JSONObject(
            """{"name":"[RD download] Add-on\n1080p","title":"Movie.2020.1080p.mkv","url":"https://addon.example/resolve/realdebrid/KEY/$hash/null/0/x.mkv"}""",
        ))!!
        assertEquals("rd", download.urlDebrid)
        assertTrue(download.cachedHint.isEmpty())
        // A plain direct link (no debrid mark) stays a direct link.
        val plain = Scrapers.parseStremioStream(JSONObject(
            """{"name":"My server\n1080p","title":"Movie.2020.1080p.mkv","url":"https://media.example/$hash.mkv"}""",
        ))!!
        assertNull(plain.urlHash)
    }

    /** An add-on that fails says so in the source list instead of "0". */
    @Test
    fun failedAddonShowsItsError() {
        assertEquals("error 502", Scrapers.problem(502))
        assertEquals("no answer", Scrapers.problem(-1))
    }

    /** The source list names a debrid only when something was looked up on it. */
    @Test
    fun directLinksDontClaimADebrid() {
        fun src(h: String, direct: Boolean) = com.adamsbuilds.valflix.scrape.Source(
            hash = h, name = h, provider = "Plexio", sizeGb = 1.0, seeders = 0, quality = "1080p", tags = emptyList(),
            directUrl = if (direct) "https://example.com/$h" else null,
        )
        fun line(all: List<com.adamsbuilds.valflix.scrape.Source>, checked: List<String>, linked: List<String> = listOf("TB", "PM"), found: Int = all.size) =
            com.adamsbuilds.valflix.scrape.ScrapeResult(all, found, linked, checkedOn = checked).checkedLine(all)
        assertEquals("All play directly", line(listOf(src("a", true), src("b", true)), emptyList()))
        assertEquals("All play directly", line(listOf(src("a", true), src("b", true)), emptyList(), linked = emptyList()))
        assertEquals("Checked on TB, PM\n1 plays directly", line(listOf(src("a", true), src("b", false)), listOf("TB", "PM")))
        assertEquals("Checked on TB, PM", line(listOf(src("b", false)), listOf("TB", "PM")))
        assertEquals("No debrid linked", line(emptyList(), emptyList(), linked = emptyList(), found = 5))
        assertEquals(null, line(emptyList(), emptyList()))
    }
}
