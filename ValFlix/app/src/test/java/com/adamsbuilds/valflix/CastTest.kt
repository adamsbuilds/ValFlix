package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.cast.CastFriendly
import com.adamsbuilds.valflix.cast.CastKind
import com.adamsbuilds.valflix.scrape.Source
import com.adamsbuilds.valflix.cast.CastMedia
import com.adamsbuilds.valflix.cast.CastMime
import com.adamsbuilds.valflix.cast.Ssdp
import com.adamsbuilds.valflix.cast.Upnp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Casting: reading what TVs and Rokus say about themselves, and what's sent to them. */
class CastTest {
    @Test fun ssdpAnswer() {
        val h = Ssdp.parseResponse(
            "HTTP/1.1 200 OK\r\nCache-Control: max-age=3600\r\nST: roku:ecp\r\nLocation: http://192.168.1.50:8060/\r\nUSN: uuid:roku:ecp:X\r\n\r\n"
        )
        assertEquals("roku:ecp", h["ST"])
        assertEquals("http://192.168.1.50:8060/", h["LOCATION"])
    }

    private val tvXml = """
        <?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName>Living Room TV &amp; Bar</friendlyName>
            <manufacturer>Sony Corporation</manufacturer>
            <UDN>uuid:abc-123</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <controlURL>/upnp/control/RenderingControl</controlURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>upnp/control/AVTransport</controlURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    @Test fun dlnaRenderer() {
        val d = Upnp.renderer(tvXml, "http://192.168.1.20:52323/dmr.xml")
        assertNotNull(d)
        d!!
        assertEquals("Living Room TV & Bar", d.name)
        assertEquals(CastKind.DLNA, d.kind)
        assertEquals("http://192.168.1.20:52323/upnp/control/AVTransport", d.address)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", d.serviceType)
        assertEquals("Sony Corporation", d.manufacturer)
    }

    @Test fun notARenderer() {
        assertNull(Upnp.renderer(tvXml.replace("AVTransport", "ContentDirectory"), "http://192.168.1.20/x.xml"))
    }

    @Test fun times() {
        assertEquals("1:02:03", Upnp.time(3_723_000))
        assertEquals("0:00:09", Upnp.time(9_500))
        assertEquals(3_723_500L, Upnp.parseTime("01:02:03.500"))
        assertEquals(63_000L, Upnp.parseTime("0:01:03"))
        assertNull(Upnp.parseTime("NOT_IMPLEMENTED"))
    }

    @Test fun whatTheTvIsSent() {
        val media = CastMedia("https://cdn.example/file.mkv?a=1&b=2", "Tom & Jerry", "", null, CastMime.of("Show.S01E01.mkv"))
        val didl = Upnp.didl(media)
        assertTrue(didl.contains("http-get:*:video/x-matroska:*"))
        assertTrue(didl.contains("a=1&amp;b=2"))
        assertTrue(didl.contains("Tom &amp; Jerry"))
        val env = Upnp.envelope("urn:schemas-upnp-org:service:AVTransport:1", "SetAVTransportURI", listOf("InstanceID" to "0", "CurrentURIMetaData" to didl))
        assertTrue(env.contains("<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"))
        // The metadata goes inside, escaped once more.
        assertTrue(env.contains("&lt;DIDL-Lite"))
    }

    @Test fun rokuDeviceInfo() {
        val xml = "<device-info><udn>x</udn><vendor-name>Roku</vendor-name><model-name>Roku Ultra</model-name>" +
            "<user-device-name>Bedroom Roku</user-device-name><friendly-device-name>Roku Ultra - 123</friendly-device-name></device-info>"
        assertEquals("Bedroom Roku", Upnp.tag(xml, "user-device-name"))
        assertEquals("Roku Ultra", Upnp.tag(xml, "model-name"))
    }

    @Test fun announcementHeaders() {
        val h = Ssdp.parseResponse("NOTIFY * HTTP/1.1\nHOST: 239.255.255.250:1900\nNT: roku:ecp\nNTS: ssdp:alive\nLOCATION: http://192.168.1.7:8060/\n\n")
        assertEquals("roku:ecp", h["NT"])
        assertEquals("http://192.168.1.7:8060/", h["LOCATION"])
    }

    @Test fun mimeTypes() {
        assertEquals("video/x-matroska", CastMime.of("Movie.2026.2160p.mkv"))
        assertEquals("video/mp4", CastMime.of("https://x/y/movie.mp4?token=1"))
        assertEquals("application/x-mpegURL", CastMime.of("https://x/master.m3u8"))
        assertEquals("mkv", CastMime.rokuFormat("video/x-matroska"))
        assertEquals("hls", CastMime.rokuFormat("application/x-mpegURL"))
    }

    private fun src(name: String, q: String = "1080p", cached: Boolean = true, size: Double = 2.0) =
        Source(hash = name, name = name, provider = "Torrentio", sizeGb = size, seeders = 1, quality = q, tags = emptyList(),
            cachedOn = if (cached) setOf("pm") else emptySet())

    @Test fun audioGuesses() {
        assertEquals(CastFriendly.Audio.BAD, CastFriendly.audioFromName("Miami.Vice.S01E03.1080p.BluRay.DTS-HD.MA.5.1.x264.mkv"))
        assertEquals(CastFriendly.Audio.BAD, CastFriendly.audioFromName("Movie.2160p.UHD.TrueHD.Atmos.7.1.mkv"))
        assertEquals(CastFriendly.Audio.OK, CastFriendly.audioFromName("Show.S01E01.1080p.WEB-DL.DDP5.1.H.264.mkv"))
        assertEquals(CastFriendly.Audio.OK, CastFriendly.audioFromName("Show.S01E01.720p.WEB.AAC.mp4"))
        assertEquals(CastFriendly.Audio.UNKNOWN, CastFriendly.audioFromName("miami.vice.s01e03.1080p.bluray.x264-rovers.mkv"))
        assertEquals(CastFriendly.Audio.BAD, CastFriendly.audioFromMime("audio/vnd.dts"))
        assertEquals(CastFriendly.Audio.OK, CastFriendly.audioFromMime("audio/eac3"))
    }

    @Test fun whatSuitsEachDevice() {
        assertTrue(CastFriendly.friendly(CastKind.DLNA, "Old.Show.S01E01.XviD.avi", CastFriendly.Audio.UNKNOWN))
        assertTrue(!CastFriendly.friendly(CastKind.CHROMECAST, "Old.Show.S01E01.XviD.avi", CastFriendly.Audio.UNKNOWN))
        assertTrue(!CastFriendly.friendly(CastKind.ROKU, "x.mkv", CastFriendly.Audio.BAD))
        assertTrue(!CastFriendly.friendly(CastKind.CHROMECAST, "Movie.2160p.DV.WEB-DL.DDP5.1.mkv", CastFriendly.Audio.OK))
        assertTrue(CastFriendly.friendly(CastKind.CHROMECAST, "Movie.2160p.HDR-DV.WEB-DL.DDP5.1.mkv", CastFriendly.Audio.OK))
        assertTrue(CastFriendly.friendly(CastKind.CHROMECAST, "Movie.1080p.DVDRip.AC3.mkv", CastFriendly.Audio.OK))
    }

    @Test fun picksTheFriendliest() {
        val playing = src("Miami.Vice.S01E03.1080p.BluRay.DTS.x264.mkv")
        val sources = listOf(
            playing,
            src("Miami.Vice.S01E03.1080p.BluRay.DTS-HD.MA.mkv"),
            src("Miami.Vice.S01E03.1080p.WEB.DDP2.0.mkv"),
            src("Miami.Vice.S01E03.720p.WEB.AAC.mp4", q = "720p"),
            src("Miami.Vice.S01E03.1080p.WEB.AAC.mp4", cached = false),
            src("Miami.Vice.S01E03.XviD.avi", q = "480p"),
        )
        // MP4 first (the cached one), even at 720p.
        assertEquals("Miami.Vice.S01E03.720p.WEB.AAC.mp4", CastFriendly.pick(CastKind.CHROMECAST, sources, playing.hash, "1080p")?.name)
        // Without an MP4, the MKV whose audio is named as compatible.
        val noMp4 = sources.filter { !it.name.endsWith(".mp4") }
        assertEquals("Miami.Vice.S01E03.1080p.WEB.DDP2.0.mkv", CastFriendly.pick(CastKind.CHROMECAST, noMp4, playing.hash, "1080p")?.name)
        // AVI only ever for DLNA TVs, and last.
        val onlyAvi = listOf(playing, src("Miami.Vice.S01E03.XviD.avi", q = "480p"))
        assertEquals(null, CastFriendly.pick(CastKind.ROKU, onlyAvi, playing.hash, "1080p"))
        assertEquals("Miami.Vice.S01E03.XviD.avi", CastFriendly.pick(CastKind.DLNA, onlyAvi, playing.hash, "1080p")?.name)
    }
}
