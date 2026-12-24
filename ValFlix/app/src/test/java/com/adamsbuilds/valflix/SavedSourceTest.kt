package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.SavedSource
import com.adamsbuilds.valflix.scrape.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** "Resume with the same source": what's kept of a source, and when it can be asked for before searching. */
@RunWith(RobolectricTestRunner::class)
class SavedSourceTest {
    private val torrent = Source(
        hash = "abc123", name = "The.Long.Voyage.2026.1080p", provider = "Add-on", sizeGb = 9.3, seeders = 40, quality = "1080p",
        tags = listOf("HEVC", "HDR"), pack = "", fileIndex = 2, cachedOn = setOf("tb", "rd"),
    )

    @Test fun aTorrentComesBackAsItWas() {
        val s = SavedSource.read(SavedSource.write(torrent))!!
        assertEquals("abc123", s.key); assertEquals(torrent.copy(seeders = 0), s.source)
        val pinned = SavedSource.read(SavedSource.write(torrent.copy(pinned = "tb")))!!
        assertEquals("abc123@tb", pinned.key); assertEquals("tb", pinned.source!!.pinned)
    }

    @Test fun linksAreNeverKept() {
        val text = SavedSource.write(torrent.copy(directUrl = "https://addon.example/made-up-key/file.mkv"))
        assertFalse(text.contains("example")); assertNull(SavedSource.read(text)!!.source)
        // Kept before this: still found by its key or name once the search is in.
        val old = SavedSource.read("abc123\nThe.Long.Voyage.2026.1080p")!!
        assertEquals("abc123", old.key); assertNull(old.source)
        assertNull(SavedSource.read(""))
    }

    @Test fun onlyDebridsThatCanCheckAreAsked() {
        val s = SavedSource("abc123", "x", torrent)
        assertEquals(listOf("tb"), s.askable(listOf("rd", "pm", "tb")))
        assertTrue(s.askable(listOf("rd")).isEmpty())
        assertTrue(SavedSource("k", "x", torrent.copy(cachedOn = setOf("tb", "pm"), pinned = "rd")).askable(listOf("tb", "pm", "rd")).isEmpty())
        assertEquals(listOf("pm"), SavedSource("k", "x", torrent.copy(cachedOn = setOf("tb", "pm"), pinned = "pm")).askable(listOf("tb", "pm", "rd")))
    }

    @Test fun onlyPartwayThrough() {
        assertTrue(SavedSource.partway(1_800_000, 7_200_000))
        assertFalse(SavedSource.partway(0, 7_200_000)); assertFalse(SavedSource.partway(7_000_000, 7_200_000)); assertFalse(SavedSource.partway(1, 1)); assertFalse(SavedSource.partway(5, 0))
    }
}
