package com.adamsbuilds.valflix.tmdb

import com.adamsbuilds.valflix.ui.key
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * What counts as anime in ValFlix's Anime section (and is kept out of Movies and TV Shows):
 * Japanese animation, or anything TMDb tags with its "anime" keyword. Western animation
 * (Toy Story, The Simpsons, Castlevania, which TMDb tags "anime inspired") is not anime.
 */
object AnimeRule {
    /** TMDb's "anime" keyword. */
    const val KEYWORD = 210024
    const val ANIMATION = 16

    /** Languages whose animation TMDb sometimes tags as anime; only those are worth a keyword lookup. */
    private val maybeTagged = setOf("zh", "cn", "ko")

    /** Anime without a lookup: true/false when the genres and language settle it, null when the tag decides. */
    fun quick(item: MediaItem): Boolean? = when {
        ANIMATION !in item.genreIds -> false
        item.originalLanguage == "ja" -> true
        item.originalLanguage in maybeTagged -> null
        else -> false
    }

    suspend fun isAnime(tmdb: Tmdb, item: MediaItem): Boolean =
        quick(item) ?: (tmdb.keywordIds(item.type, item.id)?.contains(KEYWORD) == true)

    /** The anime among [items] ([keep] true) or everything else ([keep] false), in order. */
    suspend fun filter(tmdb: Tmdb, items: List<MediaItem>, keep: Boolean): List<MediaItem> {
        if (items.isEmpty()) return items
        val unsure = items.filter { quick(it) == null }
        val tagged: Map<String, Boolean> = if (unsure.isEmpty()) emptyMap() else coroutineScope {
            unsure.map { it.key() to async { isAnime(tmdb, it) } }.associate { (k, d) -> k to d.await() }
        }
        return items.filter { (quick(it) ?: tagged[it.key()] ?: false) == keep }
    }
}
