package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.PictureSubs
import com.adamsbuilds.valflix.player.SubtitleSize
import com.adamsbuilds.valflix.ui.computeLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card sizes and subtitle text sizes. */
class SizesTest {
    /** Settings › Card size: posters Small/Large are sizes 0/1, landscape Small/Large are 1/2 (see ValFlixTheme). */
    @Test fun landscapeRowsAmongPostersMatchTheLandscapeStyle() {
        for ((w, h, tv) in listOf(Triple(960, 540, true), Triple(1280, 800, false), Triple(411, 891, false))) {
            fun wide(cardSize: Int, posters: Boolean) = computeLayout(w, h, tv, cardSize, posters).cardWidth.value
            assertEquals("small on $w", wide(1, posters = false), wide(0, posters = true), 0.01f)
            assertEquals("large on $w", wide(2, posters = false), wide(1, posters = true), 0.01f)
        }
    }

    @Test fun postersKeepTheirSize() {
        val large = computeLayout(960, 540, true, 1, true)
        assertEquals((960f - 48f - 16f * 6) / 6.9f, large.posterWidth.value, 0.01f)
    }

    private val whole = PictureSubs.Box(0f, 0f, 1f, 1f)

    /** A line at the bottom keeps its middle and bottom edge, and grows upwards. */
    @Test fun aPictureLineGrowsUpwards() {
        val line = PictureSubs.Box(0.3f, 0.85f, 0.4f, 0.08f)
        val big = PictureSubs.place(line, whole, 1.5f)!!
        assertEquals(0.6f, big.width, 0.001f); assertEquals(0.12f, big.height, 0.001f)
        assertEquals(line.centerX, big.centerX, 0.001f); assertEquals(line.bottom, big.bottom, 0.001f)
        val small = PictureSubs.place(line, whole, 0.8f)!!
        assertEquals(0.32f, small.width, 0.001f); assertEquals(line.bottom, small.bottom, 0.001f)
    }

    @Test fun aWideLineStopsAtTheSides() {
        val big = PictureSubs.place(PictureSubs.Box(0.1f, 0.85f, 0.8f, 0.06f), whole, 1.8f)!!
        assertEquals(0.96f, big.width, 0.001f); assertEquals(0.02f, big.left, 0.001f)
        assertEquals(0.06f * 1.2f, big.height, 0.001f)
        // One off to the side is moved in, not cut off.
        val side = PictureSubs.place(PictureSubs.Box(0.65f, 0.85f, 0.3f, 0.06f), whole, 1.5f)!!
        assertEquals(0.98f, side.left + side.width, 0.001f)
    }

    @Test fun signsAndNormalSizeAreLeftAlone() {
        assertNull(PictureSubs.place(PictureSubs.Box(0.4f, 0.1f, 0.2f, 0.08f), whole, 1.5f))
        assertNull(PictureSubs.place(PictureSubs.Box(0.3f, 0.85f, 0.4f, 0.08f), whole, 1f))
    }

    /** A picture the size of the screen with one line on it: the line is what counts, not the see-through rest. */
    @Test fun seeThroughMarginsDontCount() {
        val w = 100; val h = 50
        val px = IntArray(w * h)
        for (y in 42..45) for (x in 30..69) px[y * w + x] = 0xFFFFFFFF.toInt()
        val ink = PictureSubs.ink(px, w, h)
        assertEquals(0.3f, ink.left, 0.001f); assertEquals(0.4f, ink.width, 0.001f)
        assertEquals(0.84f, ink.top, 0.001f); assertEquals(0.08f, ink.height, 0.001f)
        val to = PictureSubs.place(whole, ink, 1.5f)!!
        assertEquals(1.5f, to.width, 0.001f)
        // The line itself: 60% wide, still centred, its bottom still at 92%.
        assertEquals(0.2f, to.left + ink.left * to.width, 0.001f)
        assertEquals(0.92f, to.top + ink.bottom * to.height, 0.001f)
        assertEquals(whole, PictureSubs.ink(IntArray(w * h), w, h))
    }

    @Test fun subtitleSizesGoRound() {
        assertEquals(SubtitleSize.NORMAL, SubtitleSize.of(""))
        assertEquals(1f, SubtitleSize.NORMAL.scale)
        assertEquals(SubtitleSize.LARGE, SubtitleSize.NORMAL.next)
        assertEquals(SubtitleSize.SMALL, SubtitleSize.HUGE.next)
        assertTrue(SubtitleSize.entries.zipWithNext().all { (a, b) -> a.scale < b.scale })
    }
}
