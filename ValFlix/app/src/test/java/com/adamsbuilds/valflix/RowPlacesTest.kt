package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.Shelf
import com.adamsbuilds.valflix.ui.RowPlaces
import org.junit.Assert.assertEquals
import org.junit.Test

class RowPlacesTest {
    private val item: MediaItem = Fake.shelves[0].items[0]
    private fun row(t: String) = listOf(Shelf(t, listOf(item)))
    private fun put(done: List<List<Shelf>?>, empty: Set<String> = emptySet()) =
        RowPlaces.put(listOf("next", "recent", "watchlist", "trending"), done, empty) { Shelf(it, emptyList(), waiting = true) }.map { it.title + if (it.waiting) "?" else "" }

    @Test fun everyRowHasItsPlace() {
        assertEquals(listOf("next?", "recent?", "watchlist?", "trending?"), put(listOf(null, null, null, null)))
        assertEquals(listOf("next?", "recent?", "watchlist?", "trending"), put(listOf(null, null, null, row("trending"))))
        assertEquals(listOf("next", "recent?", "trending"), put(listOf(row("next"), null, emptyList(), row("trending"))))
    }

    @Test fun aRowThatWasEmptyLastTimeHasNone() {
        assertEquals(listOf("next?", "recent?", "trending"), put(listOf(null, null, null, row("trending")), setOf("watchlist")))
        assertEquals("until it has something", listOf("next?", "recent?", "watchlist", "trending"), put(listOf(null, null, row("watchlist"), row("trending")), setOf("watchlist")))
    }

    @Test fun rowsWithNothingInThemGo() = assertEquals(listOf("trending"), put(listOf(listOf(Shelf("next", emptyList())), emptyList(), emptyList(), row("trending"))))
}
