package com.adamsbuilds.valflix.tv

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import com.adamsbuilds.valflix.ValFlixApp
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import com.adamsbuilds.valflix.ui.Rows
import com.adamsbuilds.valflix.ui.Section
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hands ValFlix's Home rows (Continue Watching, Next Up, Trending…) to Adam's Launcher, in the order
 * and with the rows set in ValFlix's own Settings › Appearance › Rows. Only the launcher may read them, since the
 * personal rows show what's being watched. One cursor row per card; picking a card opens its page.
 */
class LauncherRowsProvider : ContentProvider() {
    companion object {
        private val allowed = setOf("com.adamsbuilds.launcher")
        private const val PER_ROW = 20
        private val columns = arrayOf(
            "row_index", "row_title", "row_landscape",
            "title", "subtitle", "description", "image", "backdrop", "intent_uri", "progress",
        )
    }

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val cursor = MatrixCursor(columns)
        val caller = callingPackage
        if (caller !in allowed) {
            AppLog.w("launcher", "rows refused for $caller")
            return cursor
        }
        val app = context?.applicationContext as? ValFlixApp ?: return cursor
        val section = Section.of(uri.getQueryParameter("section") ?: "home")
        val shelves = runBlocking {
            withTimeoutOrNull(25_000) { runCatching { Rows.load(app.graph, section) }.getOrNull() }
        }.orEmpty()

        var index = 0
        shelves.forEach { shelf ->
            // Rows of Trakt lists are tiles that open a list inside ValFlix; they don't fit the launcher.
            if (!shelf.lists.isNullOrEmpty() || shelf.items.isEmpty()) return@forEach
            shelf.items.take(PER_ROW).forEach { m ->
                val subtitle = m.subtitle.ifBlank {
                    listOfNotNull(m.year.ifBlank { null }, if (m.type == MediaType.MOVIE) "Movie" else "TV Show").joinToString(" · ")
                }
                val image = if (shelf.landscape) Tmdb.img(m.stillPath ?: m.backdropPath, "w500") else Tmdb.img(m.posterPath, "w342")
                cursor.addRow(arrayOf<Any?>(
                    index,
                    shelf.title,
                    if (shelf.landscape) 1 else 0,
                    m.title,
                    subtitle,
                    m.overview.ifBlank { null },
                    image,
                    Tmdb.img(m.backdropPath ?: m.stillPath, "w1280"),
                    Launch.itemUri(m.type, m.id),
                    m.progress,
                ))
            }
            index++
        }
        AppLog.i("launcher", "gave the launcher $index ${section.label} rows")
        return cursor
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
