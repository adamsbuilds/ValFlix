package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.AddonErrors
import com.adamsbuilds.valflix.ui.cantTellCached
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class AddonErrorsTest {
    private fun of(name: String, title: String, url: String? = null, hash: String? = null, extra: JSONObject? = null) =
        AddonErrors.of(JSONObject().put("name", name).put("title", title).apply { url?.let { put("url", it) }; hash?.let { put("infoHash", it) }; extra?.let { put("behaviorHints", it) } })

    @Test fun theAddonsOwnMessageIsWhatShows() {
        assertEquals("Invalid User The user API key is not valid.",
            of("🚀 ORION", "⚠️ ERROR! \nInvalid User\nThe user API key is not valid.", "https://github.com/x/y/blob/main/videos/error.mp4?raw=true"))
        assertEquals("the add-on said there was an error", of("🪐 ORION", "⚠️ ERROR! \n\n", "https://github.com/x/y/blob/main/videos/error-general.mp4?raw=true"))
        assertEquals("Invalid config", of("[❌] Some add-on", "Error: \nInvalid config", "https://example.com"))
    }

    @Test fun keysAndAddressesNeverShow() {
        val said = of("X", "⚠️ ERROR!\nKey ABCDEFGHIJKLMNOPQRSTUVWXYZ123456 refused, see https://example.com/?key=abc", "https://example.com/videos/error.mp4")!!
        assertFalse("ABCDEFGH" in said); assertFalse("example.com" in said); assertTrue(said, "refused" in said)
        assertTrue(of("X", "⚠️ ERROR!\n" + "word ".repeat(80), "https://example.com/error.mp4")!!.length <= 111)
    }

    @Test fun realSourcesAreNeverTakenForErrors() {
        val h = "0123456789abcdef0123456789abcdef01234567"
        assertNull(of("Torrentio\n4k", "Error.2024.2160p.WEB-DL.mkv\n👤 5 💾 12 GB", hash = h))
        assertNull(of("⚠️ X", "ERROR!", hash = h))
        assertNull(of("[RD+] X", "⚠️ Error! \nThe Movie", "https://example.com/resolve/$h/error.mp4"))
        assertNull(of("Plexio", "Error\nDirect Play 1080p", "http://192.168.1.5:32400/library/error.mp4"))
        assertNull(of("Server", "Trial and Error", "http://192.168.1.5/videos/trial-and-error.mkv"))
        assertNull(of("Server", "Error Man", "http://192.168.1.5/stream/12"))
        assertNull(of("⚠️ Uncached", "The Movie 2020\n💾 4.1 GB", "https://example.com/play/error.mp4"))
        assertNull(of("Server", "⚠️ Error!", "https://example.com/error.mp4", extra = JSONObject().put("filename", "Movie.mkv")))
        assertNull(of("Server", "Some Movie", "https://example.com/movie.mp4"))
    }

    @Test fun onlyRealDebridOrAllDebridCantTell() {
        assertTrue(cantTellCached(true, listOf("RD"))); assertTrue(cantTellCached(true, listOf("RD", "AD")))
        assertFalse(cantTellCached(true, listOf("RD", "TB"))); assertFalse(cantTellCached(false, listOf("RD"))); assertFalse(cantTellCached(true, emptyList()))
    }
}
