package com.adamsbuilds.valflix.tv

import android.app.SearchManager
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.adamsbuilds.valflix.tmdb.MediaType

/** Something outside the app asked ValFlix to open a title or search (TV home, voice, links). */
sealed interface LaunchRequest {
    data class OpenItem(val type: MediaType, val id: Int) : LaunchRequest
    data class Search(val query: String?, val voice: Boolean = false) : LaunchRequest
}

object Launch {
    var request by mutableStateOf<LaunchRequest?>(null)

    fun itemUri(type: MediaType, id: Int): String = "valflix://item/${type.path}/$id"

    /** Reads a deep link (valflix://item/movie/123), a search or a voice search intent. */
    fun handle(intent: Intent?) {
        intent ?: return
        val data = intent.data
        when {
            data != null && data.scheme == "valflix" && data.host == "item" -> {
                val segs = data.pathSegments
                val type = MediaType.of(segs.getOrNull(0)) ?: return
                val id = segs.getOrNull(1)?.toIntOrNull() ?: return
                request = LaunchRequest.OpenItem(type, id)
            }
            intent.action == Intent.ACTION_SEARCH || intent.action == "com.google.android.gms.actions.SEARCH_ACTION" -> {
                request = LaunchRequest.Search(intent.getStringExtra(SearchManager.QUERY)?.trim())
            }
            else -> return
        }
        // Handled once: don't reopen it when the activity is recreated.
        intent.data = null
        intent.action = Intent.ACTION_MAIN
    }
}
