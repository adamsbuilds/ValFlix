package com.adamsbuilds.valflix

import androidx.test.core.app.ApplicationProvider
import com.adamsbuilds.valflix.core.Backup
import com.adamsbuilds.valflix.core.Prefs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BackupTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before
    fun empty() {
        context.getSharedPreferences("valflix", 0).edit().clear().commit()
        context.getSharedPreferences("valflix_progress", 0).edit().clear().commit()
    }

    @Test
    fun onlyOpensWithItsPassword() {
        val file = Backup.lock(JSONObject().put("v", 1).put("x", "secret words"), "open sesame")
        assertTrue(Backup.isOne(file))
        assertFalse(String(file, Charsets.ISO_8859_1).contains("secret words"))
        assertEquals("secret words", (Backup.open(file, "open sesame") as Backup.Opened.Ok).content.getString("x"))
        assertEquals(Backup.Opened.WrongPassword, Backup.open(file, "open says me"))
        val damaged = file.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertEquals(Backup.Opened.WrongPassword, Backup.open(damaged, "open sesame"))
        assertTrue(Backup.open("hello".toByteArray(), "open sesame") is Backup.Opened.NotOne)
    }

    private fun backup(): JSONObject {
        Prefs(context).apply {
            set("cloud.scrape", true); set("ui.style", "tv")
            setNow(mapOf("tb.key" to "tb-old", "trakt.token" to "trakt-old", "trakt.refresh" to "trakt-old-r", "ad.key" to "ad-old",
                "servers.list" to """[{"id":"aa"},{"id":"bb"}]"""))
            saveProgress("m:1", 50, 100, "a")
        }
        return Prefs(context).exportForBackup().let { JSONObject(it.toString()) }
    }

    @Test
    fun everythingComesBackAfterAReinstall() {
        val o = backup(); empty()
        Prefs(context).restoreBackup(o, sameDevice = true)
        val p = Prefs(context)
        assertTrue(p.cloudScrape)
        assertEquals("tv", p.str("ui.style"))
        assertEquals("tb-old", p.str("tb.key"))
        assertEquals("trakt-old", p.str("trakt.token"))
        assertEquals("trakt-old-r", p.str("trakt.refresh"))
        assertEquals(50L to 100L, p.getProgress("m:1"))
    }

    @Test
    fun anotherDeviceLinksTheRenewingOnesItself() {
        val o = backup(); empty()
        Prefs(context).restoreBackup(o, sameDevice = false)
        val p = Prefs(context)
        assertEquals("tb-old", p.str("tb.key"))
        assertEquals("", p.str("trakt.token"))
        assertEquals("", p.str("ui.style"))
    }

    @Test
    fun whatIsLinkedNowStays() {
        val o = backup(); empty()
        Prefs(context).apply {
            setNow(mapOf("tb.key" to "tb-new", "trakt.token" to "trakt-new", "trakt.refresh" to "trakt-new-r", "oc.token" to "oc-new",
                "servers.list" to """[{"id":"bb","n":1},{"id":"cc"}]"""))
            set("play.sub_mode", "off"); set("only.here", "x")
            saveProgress("m:1", 80, 100, "b")
        }
        Prefs(context).restoreBackup(o, sameDevice = true)
        val p = Prefs(context)
        assertEquals("tb-new", p.str("tb.key"))
        assertEquals("trakt-new", p.str("trakt.token"))
        assertEquals("trakt-new-r", p.str("trakt.refresh"))
        // Linked since the backup: not in it, and still not taken away.
        assertEquals("oc-new", p.str("oc.token"))
        // Not linked now: the backup's.
        assertEquals("ad-old", p.str("ad.key"))
        val servers = org.json.JSONArray(p.str("servers.list"))
        assertEquals(listOf("bb", "cc", "aa"), (0 until servers.length()).map { servers.getJSONObject(it).getString("id") })
        assertEquals(1, servers.getJSONObject(0).getInt("n"))
        // A setting the backup doesn't have goes back to how it starts.
        assertEquals("", p.str("only.here"))
        // The newer resume point.
        assertEquals(80L to 100L, p.getProgress("m:1"))
    }
}
