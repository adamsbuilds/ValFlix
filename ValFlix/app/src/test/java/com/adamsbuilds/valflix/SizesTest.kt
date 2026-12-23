package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.SubtitleSize
import com.adamsbuilds.valflix.ui.computeLayout
import org.junit.Assert.assertEquals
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

    @Test fun subtitleSizesGoRound() {
        assertEquals(SubtitleSize.NORMAL, SubtitleSize.of(""))
        assertEquals(1f, SubtitleSize.NORMAL.scale)
        assertEquals(SubtitleSize.LARGE, SubtitleSize.NORMAL.next)
        assertEquals(SubtitleSize.SMALL, SubtitleSize.HUGE.next)
        assertTrue(SubtitleSize.entries.zipWithNext().all { (a, b) -> a.scale < b.scale })
    }
}
