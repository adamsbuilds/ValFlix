package com.adamsbuilds.valflix.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.adamsbuilds.valflix.tmdb.MediaType

/** A favorited movie or show; [anime] decides whether it's under Favorite Anime. */
data class Favorite(val type: MediaType, val id: Int, val anime: Boolean, val at: Long)

/**
 * Favorites, kept on this device (whatever the watch provider is). Read from Compose, so hearts on
 * cards and the details page follow changes at once. Saved as "m:<id>:<anime 0/1>:<added ms>;…".
 */
class Favorites(private val prefs: Prefs) {
    private var list by mutableStateOf(read())

    private fun read(): List<Favorite> = prefs.str(KEY).split(";").mapNotNull { e ->
        val p = e.split(":")
        if (p.size != 4) return@mapNotNull null
        val type = when (p[0]) { "m" -> MediaType.MOVIE; "t" -> MediaType.TV; else -> return@mapNotNull null }
        val id = p[1].toIntOrNull() ?: return@mapNotNull null
        Favorite(type, id, p[2] == "1", p[3].toLongOrNull() ?: 0L)
    }

    private fun write(new: List<Favorite>) {
        list = new
        prefs.set(KEY, new.joinToString(";") { f ->
            "${if (f.type == MediaType.MOVIE) "m" else "t"}:${f.id}:${if (f.anime) 1 else 0}:${f.at}"
        })
    }

    /** Newest first. */
    fun all(): List<Favorite> = list.sortedByDescending { it.at }

    fun has(type: MediaType, id: Int): Boolean = list.any { it.type == type && it.id == id }

    fun add(type: MediaType, id: Int, anime: Boolean) {
        if (has(type, id)) return
        write(list + Favorite(type, id, anime, System.currentTimeMillis()))
    }

    fun remove(type: MediaType, id: Int) = write(list.filterNot { it.type == type && it.id == id })

    private companion object { const val KEY = "favorites" }
}
