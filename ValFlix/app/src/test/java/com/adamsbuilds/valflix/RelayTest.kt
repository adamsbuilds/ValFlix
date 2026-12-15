package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.Relay
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Paste from phone and settings transfer: encryption both ways, and what a transfer carries. */
@RunWith(RobolectricTestRunner::class)
class RelayTest {
    private val session = Relay.Session("AAAAAAAAAAAAAAAAAAAAAA", "rt", "123456", Long.MAX_VALUE)

    @Test fun pasteFromPhoneOpensWhatThePhoneSealed() {
        val key = ByteArray(32) { it.toByte() }
        val paste = Relay.Paste(session, key)
        assertTrue(paste.url.startsWith("${Relay.BASE}/p/${session.id}#k="))
        assertEquals(key.toList(), Relay.unb64(paste.url.substringAfter("#k=")).toList())
        // What the phone page does (WebCrypto AES-GCM, 12-byte IV in front).
        val iv = ByteArray(12) { 7 }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val ct = c.doFinal(JSONObject().put("text", "  https://addon.example/abc/manifest.json ").toString().toByteArray())
        assertEquals("https://addon.example/abc/manifest.json", paste.open(Relay.b64(iv + ct)))
        assertNull(Relay.Paste(session, ByteArray(32)).open(Relay.b64(iv + ct)))
    }

    @Test fun onlyTheReceiverOpensTheSettings() {
        val receiver = Relay.Receiver(session)
        val sender = Relay.Sender(session.id, receiver.publicKey)
        val sealed = sender.seal(JSONObject().put("hello", "world"))
        val (opened, words) = receiver.open(sealed)!!
        assertEquals("world", opened.getString("hello"))
        assertEquals(sender.words, words)
        assertEquals(3, words.split("·").size)
        // Another device with its own key can't.
        assertNull(Relay.Receiver(session).open(sealed))
    }

    @Test fun transferLeavesRenewingSignInsAndDeviceThingsBehind() {
        val prefs = Prefs(RuntimeEnvironment.getApplication())
        prefs.setNow(mapOf(
            "trakt.token" to "t", "trakt.refresh" to "r", "trakt.mylists" to "lists", "rd.token" to "rd",
            "mdblist.token" to "m", "mdblist.key" to "mk", "tb.key" to "torbox", "easynews.user" to "me",
            "punchplay.device_id" to "dev", "update.skip" to "x", "scraper.custom_addons" to "https://a.example",
            "autoplay.on" to true,
        ))
        val out = prefs.exportForTransfer().getJSONObject("prefs")
        listOf("trakt.token", "trakt.refresh", "rd.token", "mdblist.token", "punchplay.device_id", "update.skip").forEach {
            assertFalse(it, out.has(it))
        }
        listOf("trakt.mylists", "mdblist.key", "tb.key", "easynews.user", "scraper.custom_addons", "autoplay.on").forEach {
            assertTrue(it, out.has(it))
        }
        assertEquals("torbox", out.getJSONObject("tb.key").getString("v"))
        assertTrue(Prefs.transferable("rows.home"))
        assertFalse(Prefs.transferable("simkl.token"))
        // Visual Style stays with each device.
        assertFalse(Prefs.transferable("ui.style"))
        assertTrue(Prefs.transferable("ui.posters"))
    }

    @Test
    fun addonLinksShowOnlyTheirSiteInTheLog() {
        // Made-up keys, in the ways add-ons keep them in their addresses.
        val links = mapOf(
            "https://torrentio.strem.fun/providers=yts|realdebrid=ABCDEFGHIJKLMNOPQRSTUVWX12345/manifest.json" to "torrentio.strem.fun",
            "https://comet.example.com/eyJkZWJyaWRBcGlLZXkiOiIwMTIzIn0=/manifest.json" to "comet.example.com",
            "https://stremthru.example.com/stremio/torz/eyJzdG9yZXMiOltdfQ/manifest.json?token=zz11yy22" to "stremthru.example.com",
            "https://user:secret@addon.example.com/abc" to "addon.example.com",
            "addon.example.com/key=0000aaaa1111" to "addon.example.com",
        )
        links.forEach { (url, site) -> assertEquals(url, site, com.adamsbuilds.valflix.scrape.AddonLinks.forLog(url)) }
    }
}
