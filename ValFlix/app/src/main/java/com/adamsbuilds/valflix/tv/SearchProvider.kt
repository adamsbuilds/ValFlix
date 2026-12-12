package com.adamsbuilds.valflix.tv

import android.app.SearchManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.BaseColumns
import com.adamsbuilds.valflix.ValFlixApp
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lets the TV's own search (where the launcher offers it) show ValFlix titles. Picking one
 * opens its page in ValFlix through a valflix://item link.
 */
class SearchProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val columns = arrayOf(
            BaseColumns._ID,
            SearchManager.SUGGEST_COLUMN_TEXT_1,
            SearchManager.SUGGEST_COLUMN_TEXT_2,
            SearchManager.SUGGEST_COLUMN_RESULT_CARD_IMAGE,
            SearchManager.SUGGEST_COLUMN_INTENT_DATA,
            SearchManager.SUGGEST_COLUMN_CONTENT_TYPE,
            SearchManager.SUGGEST_COLUMN_PRODUCTION_YEAR,
            // Android TV drops an app's results without these three: name, year and length.
            SearchManager.SUGGEST_COLUMN_DURATION,
            SearchManager.SUGGEST_COLUMN_IS_LIVE,
        )
        val cursor = MatrixCursor(columns)
        val q = (selectionArgs?.firstOrNull() ?: uri.lastPathSegment).orEmpty().trim()
        if (q.length < 2 || q == SearchManager.SUGGEST_URI_PATH_QUERY) return cursor
        val app = context?.applicationContext as? ValFlixApp ?: return cursor
        val tmdb = app.graph.tmdb
        val results = runBlocking { withTimeoutOrNull(6_000) { runCatching { tmdb.search(q) }.getOrNull() } }.orEmpty()
            .filter { it.type == MediaType.MOVIE || it.type == MediaType.TV }.take(8)
        // Running times come from each title's details (looked up together, kept in TMDb's cache).
        val minutes: Map<Pair<MediaType, Int>, Int> = runBlocking {
            withTimeoutOrNull(5_000) {
                coroutineScope {
                    results.map { m -> async { (m.type to m.id) to (runCatching { tmdb.details(m.type, m.id)?.runtime }.getOrNull() ?: 0) } }.awaitAll().toMap()
                }
            }
        }.orEmpty()
        results.forEachIndexed { i, m ->
            cursor.addRow(arrayOf<Any?>(
                i,
                m.title,
                listOfNotNull(m.year.takeIf { it.isNotBlank() }, if (m.type == MediaType.MOVIE) "Movie" else "TV Show").joinToString(" · "),
                Tmdb.img(m.posterPath, "w342"),
                Launch.itemUri(m.type, m.id),
                "video/mp4",
                m.year.toIntOrNull() ?: 0,
                (minutes[m.type to m.id] ?: 0) * 60_000L,
                0,
            ))
        }
        return cursor
    }

    override fun getType(uri: Uri): String = SearchManager.SUGGEST_MIME_TYPE
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
