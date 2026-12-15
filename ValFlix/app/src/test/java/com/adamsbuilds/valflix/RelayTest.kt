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
    fun addonLinksLoseTheirKeysInTheLog() {
        val torrentio = com.adamsbuilds.valflix.scrape.AddonLinks.forLog(
            "https://torrentio.strem.fun/providers=yts,eztv|realdebrid=ABCDEFGHIJKLMNOPQRSTUVWX12345|qualityfilter=480p"
        )
        assertTrue(torrentio, torrentio.contains("realdebrid=[Real-Debrid key]"))
        assertTrue(torrentio, torrentio.contains("providers=yts,eztv"))
        assertFalse(torrentio, torrentio.contains("ABCDEFGHIJ"))
        val json = """{"debridService":"torbox","debridApiKey":"0123456789abcdef0123456789abcdef","indexers":["x"]}"""
        val b64 = android.util.Base64.encodeToString(json.toByteArray(), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
        val comet = com.adamsbuilds.valflix.scrape.AddonLinks.forLog("https://comet.example.com/$b64")
        assertTrue(comet, comet.contains("[TorBox key]"))
        assertFalse(comet, comet.contains("0123456789abcdef"))
        val sealed = com.adamsbuilds.valflix.scrape.AddonLinks.forLog("https://aio.example.com/stremio/a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8")
        assertTrue(sealed, sealed.contains("[config hidden]"))
        // Base64 with "=" padding: once mistaken for key=value settings and logged whole. Made-up keys.
        for (extra in listOf("", "x", "xy")) {
            val padded = """{"api_key":"0000aaaa1111bbbb2222cccc3333dddd","provider":"premiumize","providerKey":"fakekey9999zzzz$extra"}"""
            for (flags in listOf(android.util.Base64.DEFAULT, android.util.Base64.URL_SAFE)) {
                val enc = android.util.Base64.encodeToString(padded.toByteArray(), flags or android.util.Base64.NO_WRAP)
                val out = com.adamsbuilds.valflix.scrape.AddonLinks.forLog("https://addon.example.com/$enc/manifest.json")
                assertFalse(out, out.contains("fakekey9999"))
                assertFalse(out, out.contains("0000aaaa1111"))
                assertFalse(out, out.contains(enc.take(20)))
            }
        }
        // StremThru's stores: a store code and a short key ({"c":"pm","t":…}). Made-up keys.
        val stores = """{"indexers":null,"stores":[{"c":"oc","t":"zz11yy22xx33ww44"},{"c":"pm","t":"qq55pp66oo77nn88"}],"cached":true}"""
        val st = android.util.Base64.encodeToString(stores.toByteArray(), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
        val torz = com.adamsbuilds.valflix.scrape.AddonLinks.forLog("https://stremthru.example.com/stremio/torz/$st/manifest.json")
        assertFalse(torz, torz.contains("zz11yy22"))
        assertFalse(torz, torz.contains("qq55pp66"))
        assertTrue(torz, torz.contains("[Premiumize key]"))
    }
}
