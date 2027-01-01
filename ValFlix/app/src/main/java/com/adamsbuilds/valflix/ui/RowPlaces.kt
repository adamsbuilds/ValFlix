package com.adamsbuilds.valflix.ui

import com.adamsbuilds.valflix.tmdb.Shelf

/** Which rows a page shows while some are still loading. */
internal object RowPlaces {
    fun filled(s: Shelf): Boolean = s.items.isNotEmpty() || !s.lists.isNullOrEmpty() || !s.collections.isNullOrEmpty()

    /** [done]: each row's shelves, null while it loads. Those in [empty] had nothing last time, and get no place until they do. */
    fun put(ids: List<String>, done: List<List<Shelf>?>, empty: Set<String>, place: (String) -> Shelf): List<Shelf> =
        ids.flatMapIndexed { i, id -> done[i]?.filter(::filled) ?: if (id in empty) emptyList() else listOf(place(id)) }.distinctBy { it.title }
}
